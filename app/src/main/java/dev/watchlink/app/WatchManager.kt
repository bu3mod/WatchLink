package dev.watchlink.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.TimeZone
import java.util.UUID

enum class ConnState { DISCONNECTED, CONNECTING, SETUP, READY }

/** History rows are [NotificationHistoryEntry] (persisted, v1.2.1). */

data class WatchState(
    val conn: ConnState = ConnState.DISCONNECTED,
    val bluetoothOn: Boolean = true,
    val deviceAddress: String? = null,
    val deviceName: String? = null,
    val rememberedAddress: String? = null,
    val rememberedName: String? = null,
    val protocolVersion: String? = null,
    val battery: Int? = null,
    val steps: Protocol.StepInfo? = null,
    val heartRate: Int? = null,
    val spo2: Int? = null,
    val measuringHr: Boolean = false,
    val measuringSpo2: Boolean = false,
    val sleep: Protocol.SleepSummary? = null,
    val firmware: String? = null,
    val deviceInfo: Protocol.DeviceInfo? = null,
    val lastSyncMillis: Long = 0L,
    val statusMessage: String? = null
)

/**
 * BLE connection engine + app state, shared by the UI, the foreground
 * service, and the notification listener. All GATT work is serialized on
 * the main handler through an op queue (Android allows one outstanding
 * GATT operation), carrying over the race fixes proven in the test app:
 * MTU negotiation is a queued op, write-without-response has a single
 * timer driver, packet reassembly is streaming (concatenation/resync),
 * and late callbacks from timed-out ops are consumed as stale instead of
 * advancing the next op.
 *
 * No network anything: BLE and local storage only.
 */
object WatchManager {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var appContext: Context
    private var adapter: BluetoothAdapter? = null

    private val _state = MutableStateFlow(WatchState())
    val state: StateFlow<WatchState> = _state.asStateFlow()

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    private val _forwarded = MutableStateFlow<List<NotificationHistoryEntry>>(emptyList())
    val forwarded: StateFlow<List<NotificationHistoryEntry>> = _forwarded.asStateFlow()

    private var gatt: BluetoothGatt? = null
    private var targetAddress: String? = null
    private var targetName: String? = null
    private var userInitiatedConnect = false
    private var reconnectAttempt = 0
    private var reconnectRunnable: Runnable? = null
    private var connectTimeout: Runnable? = null

    private val chars = HashMap<String, BluetoothGattCharacteristic>()
    private var chunkSize = 20
    private var protocolVersion: String? = null
    private var ready = false
    private val reassembler = PacketReassembler()

    // Notifications waiting for a connection. Persisted (Prefs) so a
    // process kill does not silently drop them (v1.2.1); bounded by
    // count + age, and every drop is written to history.
    private val pendingNotifications = ArrayDeque<QueuedNotification>()
    private var nextNotificationId = System.currentTimeMillis()

    // Zombie-connection detection: last time any GATT callback arrived.
    private var lastGattActivityAt = System.currentTimeMillis()
    private var connStateSince = System.currentTimeMillis()
    private var pingInFlight = false

    // A ring that could not fire because of a transient disconnect is
    // kept and fired on the next ready connection if still fresh.
    private data class PendingRing(val appLabel: String, val count: Int, val atMillis: Long)
    private var pendingRing: PendingRing? = null

    private val recentExclusions = HashMap<String, Long>()

    // Ring-after-notification (v1.2.0): decision policy + a generation
    // counter so a ring scheduled before a disconnect cannot fire on a
    // later connection.
    private val ringPolicy = RingAfterNotificationPolicy()
    private var ringGeneration = 0

    // ---- GATT op queue ----
    private sealed class Op {
        // Packet built when the op starts so framing matches the chunk
        // size negotiated by then (e.g. queued behind a pending MTU op).
        class Write(
            val command: Int,
            val payload: ByteArray?,
            val label: String,
            val onDone: (() -> Unit)? = null,
            val onFailure: (() -> Unit)? = null
        ) : Op()
        class Read(
            val uuid: String,
            val label: String,
            val onFailure: (() -> Unit)? = null
        ) : Op()
        class Notify(val uuid: String) : Op()
        object Mtu : Op()
    }
    private val opQueue = ArrayDeque<Op>()
    private var opBusy = false
    private var currentOp: Op? = null
    private var currentWrite: ByteArray? = null
    private var currentWriteOffset = 0
    private var opTimeout: Runnable? = null
    private var mtuRequested = false

    // Generation guard + single-driver write state machine + stale
    // callback consumption: see class doc.
    private var opGeneration = 0
    private var currentOpGen = 0
    private var writeStep = 0
    private var pendingWriteStep = -1
    private var currentWriteType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
    private val staleCallbacks = HashMap<String, Int>()

    private fun staleKey(op: Op): String? = when (op) {
        is Op.Read -> "read:${op.uuid}"
        is Op.Notify -> "notify:${op.uuid}"
        is Op.Write -> if (currentWriteType ==
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) null else "write"
        Op.Mtu -> "mtu"
    }

    private fun consumeStale(key: String): Boolean {
        val n = staleCallbacks[key] ?: 0
        if (n <= 0) return false
        if (n == 1) staleCallbacks.remove(key) else staleCallbacks[key] = n - 1
        log("遅れて来たコールバックを無視: $key")
        return true
    }

    private fun resetOpState() {
        ringGeneration++
        // Fail queued/current writes explicitly instead of dropping
        // them silently: notification writes re-queue themselves and
        // rings schedule a retry from their onFailure (v1.2.1).
        val dropped = (listOfNotNull(currentOp) + opQueue)
            .filterIsInstance<Op.Write>()
        opQueue.clear()
        opBusy = false
        currentOp = null
        currentWrite = null
        pendingWriteStep = -1
        opGeneration++
        opTimeout?.let { handler.removeCallbacks(it) }
        opTimeout = null
        staleCallbacks.clear()
        mtuRequested = false
        pingInFlight = false
        dropped.forEach { op ->
            try { op.onFailure?.invoke() } catch (_: Exception) {}
        }
    }

    // ---- lifecycle ----

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        Prefs.init(appContext)
        val bm = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        adapter = bm?.adapter
        _state.update {
            it.copy(
                bluetoothOn = adapter?.isEnabled == true,
                rememberedAddress = Prefs.deviceAddress,
                rememberedName = Prefs.deviceName,
                lastSyncMillis = Prefs.lastSyncMillis,
                battery = Prefs.lastBattery.takeIf { b -> b in 0..100 }
            )
        }
        // Re-sync when the phone clock / timezone changes.
        val timeFilter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        appContext.registerReceiver(timeReceiver, timeFilter)
        val btFilter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        appContext.registerReceiver(bluetoothReceiver, btFilter)
        // Restore persisted history + offline queue (process-death safe).
        _forwarded.value = NotificationStore.decodeHistory(Prefs.historyRaw)
        val restored = NotificationStore.decodeQueue(Prefs.queueRaw)
        val nowMs = System.currentTimeMillis()
        for (q in restored) {
            if (nowMs - q.queuedAt <= QUEUE_EXPIRY_MILLIS) {
                pendingNotifications.addLast(q)
            } else {
                updateHistory(q.id, "失敗（保留期限切れ）")
            }
        }
        if (restored.isNotEmpty()) {
            log("保留通知を復元: ${pendingNotifications.size}件（期限切れ${restored.size - pendingNotifications.size}件）")
            persistQueue()
        }
        log("WatchLink 起動（ネットワーク権限なし・BLEのみ・MAC接続）")
        log("端末メーカー: ${BackgroundGuide.maker} (${android.os.Build.MANUFACTURER})")
        ensureKeepAlive()
        maybeAutoReconnect(immediate = true)
    }

    private val timeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            log("時刻/タイムゾーン変更を検出")
            if (ready && Prefs.settings.value.autoTimeSync) syncTime()
        }
    }

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val on = adapter?.isEnabled == true
            _state.update { it.copy(bluetoothOn = on) }
            log("Bluetooth ${if (on) "ON" else "OFF"}")
            if (on) {
                ensureKeepAlive()
                maybeAutoReconnect(immediate = true)
            }
        }
    }

    /**
     * Connect-only permission model (v1.1.0, no scanning): Android 12+
     * needs BLUETOOTH_CONNECT; older versions connect under the normal
     * BLUETOOTH permission. No BLUETOOTH_SCAN, no location.
     */
    fun hasBluetoothPermission(): Boolean {
        if (!::appContext.isInitialized) return false
        return if (Build.VERSION.SDK_INT >= 31) {
            appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun log(msg: String) {
        val line = "%tT %s".format(System.currentTimeMillis(), msg)
        _log.update { (it + line).takeLast(300) }
    }

    private fun setStatus(msg: String?) = _state.update { it.copy(statusMessage = msg) }

    // ---- connection (by MAC address; no scanning) ----

    /**
     * True when the user wants the connection kept alive in the
     * background: a MAC is saved, auto-reconnect and keep-alive are on,
     * and they have not explicitly disconnected. Every revival mechanism
     * (FGS restart, boot, alarm, periodic worker, watchdog) checks this
     * first so we never fight an explicit user action.
     */
    fun shouldKeepAlive(): Boolean = try {
        Prefs.deviceAddress != null &&
            Prefs.settings.value.autoReconnect &&
            Prefs.settings.value.keepAlive &&
            !Prefs.manualDisconnect
    } catch (_: Exception) {
        false
    }

    /** Starts the keep-alive layers (FGS + periodic revival worker). */
    fun ensureKeepAlive() {
        if (!::appContext.isInitialized) return
        if (shouldKeepAlive()) {
            WatchService.start(appContext)
            KeepAliveWorker.schedule(appContext)
        }
    }

    /** Called when the keep-alive / auto-reconnect toggles change. */
    fun applyKeepAliveSettings() {
        handler.post {
            if (Prefs.settings.value.keepAlive && Prefs.settings.value.autoReconnect) {
                ensureKeepAlive()
                maybeAutoReconnect(immediate = true)
            } else {
                // User turned it off: stop every revival layer.
                cancelReconnect()
                KeepAliveWorker.cancel(appContext)
                WatchService.cancelRestart(appContext)
                WatchService.stop(appContext)
                log("常駐/自動再接続を停止しました（設定OFF）")
            }
        }
    }

    /**
     * Periodic watchdog (from the FGS loop and the revival worker):
     * if we should be connected but have no GATT, reconnect. A pending
     * autoConnect connection (gatt != null, CONNECTING) is left alone —
     * the Bluetooth stack completes it when the watch is in range.
     */
    fun watchdogTick() {
        handler.post {
            if (!shouldKeepAlive()) return@post
            ensureKeepAlive()
            when {
                gatt == null && _state.value.conn == ConnState.DISCONNECTED ->
                    maybeAutoReconnect(immediate = true)
                gatt != null && _state.value.conn == ConnState.DISCONNECTED -> {
                    log("ウォッチドッグ: 古いGATTを閉じて再接続")
                    closeGatt()
                    maybeAutoReconnect(immediate = true)
                }
                _state.value.conn == ConnState.READY -> {
                    WatchService.refreshNotification(appContext)
                    NotificationForwarderService.ensureBound(appContext)
                    // Zombie GATT: UI says READY but the link silently
                    // died (common after Xiaomi/Samsung kills / range
                    // loss without a disconnect callback). Ping with a
                    // battery read; a failed ping forces reconnect.
                    val idle = System.currentTimeMillis() - lastGattActivityAt
                    if (idle > ZOMBIE_IDLE_MILLIS && !pingInFlight) {
                        pingInFlight = true
                        log("接続確認ping送信（無通信${idle / 1000}秒）")
                        enqueue(Op.Read(Protocol.CHAR_BATTERY, "接続確認") {
                            pingInFlight = false
                            log("接続確認ping失敗: ゾンビ接続として再接続します")
                            forceReconnect()
                        })
                    }
                }
                _state.value.conn == ConnState.SETUP &&
                    System.currentTimeMillis() - connStateSince > SETUP_TIMEOUT_MILLIS -> {
                    log("接続セットアップが進まないため再接続します")
                    forceReconnect()
                }
            }
        }
    }

    /** Tears down a zombie/stuck GATT and reconnects to the saved MAC. */
    private fun forceReconnect() {
        ready = false
        cancelConnectTimeout()
        resetOpState()
        closeGatt()
        _state.update { it.copy(conn = ConnState.DISCONNECTED) }
        connStateSince = System.currentTimeMillis()
        if (!Prefs.manualDisconnect && Prefs.deviceAddress != null) {
            maybeAutoReconnect(immediate = true)
        }
    }

    /**
     * Saves the MAC from settings. With [connectNow] it also connects
     * immediately; changing the MAC while connected drops the old watch
     * first. Returns false (and sets a status message) for invalid input.
     */
    fun saveMac(input: String, connectNow: Boolean): Boolean {
        val mac = MacAddress.normalize(input)
        if (mac == null) {
            setStatus("MACアドレスの形式が正しくありません（例: AA:BB:CC:DD:EE:FF）")
            return false
        }
        handler.post {
            val changed = mac != Prefs.deviceAddress
            Prefs.setMacAddress(mac)
            _state.update {
                it.copy(
                    rememberedAddress = mac,
                    rememberedName = if (changed) null else it.rememberedName,
                    statusMessage = null
                )
            }
            log("MACアドレスを保存: $mac")
            if (changed && (gatt != null || _state.value.conn != ConnState.DISCONNECTED)) {
                cancelReconnect()
                cancelConnectTimeout()
                resetOpState()
                ready = false
                closeGatt()
                _state.update { it.copy(conn = ConnState.DISCONNECTED) }
                log("MAC変更のため旧デバイスとの接続を切りました")
            }
            if (connectNow) {
                Prefs.manualDisconnect = false
                userInitiatedConnect = true
                reconnectAttempt = 0
                cancelReconnect()
                doConnect(mac, Prefs.deviceName, autoConnect = false)
            } else if (changed) {
                maybeAutoReconnect(immediate = true)
            }
            ensureKeepAlive()
        }
        return true
    }

    /** Manual (re)connect to the saved MAC, direct-connect first. */
    fun connectSaved() {
        handler.post {
            val mac = Prefs.deviceAddress ?: run {
                setStatus("設定でMACアドレスを入力してください")
                return@post
            }
            Prefs.manualDisconnect = false
            userInitiatedConnect = true
            reconnectAttempt = 0
            cancelReconnect()
            doConnect(mac, Prefs.deviceName, autoConnect = false)
            ensureKeepAlive()
        }
    }

    /**
     * Connection strategy: a direct connect (autoConnect=false) is fast
     * when the watch is in range, so manual connects and the first
     * attempt use it, with a 20s timeout. If that fails (out of range,
     * status 133, …) we fall back to a pending autoConnect=true
     * connection, which the Bluetooth stack completes by itself when
     * the watch comes back — low power, no scanning, survives the UI
     * being closed. Auto-reconnect after a drop goes straight to
     * autoConnect after a short backoff.
     */
    @SuppressLint("MissingPermission")
    private fun doConnect(address: String, name: String?, autoConnect: Boolean) {
        if (!hasBluetoothPermission()) {
            setStatus("Bluetooth権限が必要です")
            return
        }
        val ad = adapter
        if (ad == null || !ad.isEnabled) {
            setStatus("Bluetoothがオフです")
            _state.update { it.copy(bluetoothOn = false) }
            return
        }
        cancelConnectTimeout()
        closeGatt()
        resetOpState()
        ready = false
        chunkSize = 20
        protocolVersion = null
        reassembler.reset()
        targetAddress = address
        targetName = name
        _state.update {
            it.copy(
                conn = ConnState.CONNECTING,
                deviceAddress = address,
                deviceName = name,
                protocolVersion = null,
                statusMessage = null
            )
        }
        log("接続開始: $address${if (autoConnect) " (自動再接続・待機)" else ""}")
        val device = try {
            ad.getRemoteDevice(address)
        } catch (e: Exception) {
            log("デバイス取得失敗: ${e.message}")
            _state.update { it.copy(conn = ConnState.DISCONNECTED) }
            return
        }
        gatt = device.connectGatt(appContext, autoConnect, gattCallback,
            BluetoothDevice.TRANSPORT_LE)
        if (!autoConnect) {
            val timeout = Runnable {
                if (_state.value.conn != ConnState.CONNECTING) return@Runnable
                log("直接接続タイムアウト")
                closeGatt()
                _state.update { it.copy(conn = ConnState.DISCONNECTED) }
                if (!Prefs.manualDisconnect && Prefs.settings.value.autoReconnect &&
                    Prefs.deviceAddress == address
                ) {
                    setStatus("ウォッチが見つかりません。近くに来たら自動で接続します")
                    doConnect(address, name, autoConnect = true)
                } else {
                    setStatus("接続できませんでした。MACアドレスとウォッチの電源を確認してください")
                }
            }
            connectTimeout = timeout
            handler.postDelayed(timeout, 20_000)
        }
        ensureKeepAlive()
    }

    private fun cancelConnectTimeout() {
        connectTimeout?.let { handler.removeCallbacks(it) }
        connectTimeout = null
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        try { gatt?.disconnect() } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null
        chars.clear()
    }

    /** User pressed 切断: stay disconnected until they connect again. */
    fun disconnect() {
        handler.post {
            Prefs.manualDisconnect = true
            userInitiatedConnect = false
            cancelReconnect()
            cancelConnectTimeout()
            resetOpState()
            ready = false
            closeGatt()
            _state.update {
                it.copy(conn = ConnState.DISCONNECTED, measuringHr = false, measuringSpo2 = false)
            }
            log("切断しました（自動再接続・常駐は停止）")
            KeepAliveWorker.cancel(appContext)
            WatchService.cancelRestart(appContext)
            WatchService.stop(appContext)
        }
    }

    fun forget() {
        handler.post {
            cancelReconnect()
            cancelConnectTimeout()
            resetOpState()
            ready = false
            closeGatt()
            Prefs.forgetDevice()
            targetAddress = null
            targetName = null
            _state.update {
                it.copy(
                    conn = ConnState.DISCONNECTED,
                    deviceAddress = null,
                    deviceName = null,
                    rememberedAddress = null,
                    rememberedName = null,
                    battery = null,
                    steps = null,
                    firmware = null,
                    deviceInfo = null
                )
            }
            log("ウォッチの登録（MACアドレス）を削除しました")
            KeepAliveWorker.cancel(appContext)
            WatchService.cancelRestart(appContext)
            WatchService.stop(appContext)
        }
    }

    private fun cancelReconnect() {
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        reconnectRunnable = null
    }

    /** Schedules / performs auto-reconnect to the saved MAC. */
    fun maybeAutoReconnect(immediate: Boolean = false) {
        handler.post {
            val address = Prefs.deviceAddress ?: return@post
            if (!Prefs.settings.value.autoReconnect) return@post
            if (Prefs.manualDisconnect) return@post
            if (gatt != null || _state.value.conn != ConnState.DISCONNECTED) return@post
            if (!hasBluetoothPermission()) return@post
            if (adapter?.isEnabled != true) return@post
            cancelReconnect()
            val delay = if (immediate) 0L else ReconnectBackoff.delayMillis(reconnectAttempt)
            log("自動再接続を${delay / 1000}秒後に試行")
            val r = Runnable {
                reconnectAttempt++
                userInitiatedConnect = false
                doConnect(address, Prefs.deviceName, autoConnect = true)
            }
            reconnectRunnable = r
            handler.postDelayed(r, delay)
            ensureKeepAlive()
        }
    }

    private fun onDisconnected(status: Int) {
        val wasReady = ready
        ready = false
        cancelConnectTimeout()
        resetOpState()
        closeGatt()
        _state.update {
            it.copy(conn = ConnState.DISCONNECTED, measuringHr = false, measuringSpo2 = false)
        }
        log("切断されました status=$status${if (wasReady) "" else "（接続確立前）"}")
        if (!Prefs.manualDisconnect && Prefs.deviceAddress != null &&
            Prefs.settings.value.autoReconnect
        ) {
            setStatus("切断されました。再接続を試みます…")
            ensureKeepAlive()
            maybeAutoReconnect()
        } else {
            setStatus("切断されました")
            if (Prefs.deviceAddress == null || Prefs.manualDisconnect) {
                WatchService.stop(appContext)
            }
        }
    }

    // ---- GATT callbacks (serialized on the main handler) ----

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (g !== gatt) return@post
                lastGattActivityAt = System.currentTimeMillis()
                log("接続状態変化: status=$status state=$newState")
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        cancelConnectTimeout()
                        reconnectAttempt = 0
                        connStateSince = System.currentTimeMillis()
                        _state.update { it.copy(conn = ConnState.SETUP) }
                        handler.postDelayed({
                            if (g === gatt) try { g.discoverServices() } catch (_: Exception) {}
                        }, 500)
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> onDisconnected(status)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post { if (g === gatt) onServicesReady(g, status) }
        }

        @Deprecated("deprecated in API 33")
        override fun onCharacteristicRead(
            g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int
        ) {
            @Suppress("DEPRECATION")
            val value = ch.value ?: ByteArray(0)
            val uuid = ch.uuid.toString().lowercase()
            handler.post { onReadCallback(g, uuid, value, status) }
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int
        ) {
            val uuid = ch.uuid.toString().lowercase()
            handler.post { onReadCallback(g, uuid, value, status) }
        }

        @Deprecated("deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = ch.value ?: ByteArray(0)
            val uuid = ch.uuid.toString().lowercase()
            handler.post { if (g === gatt) handleNotify(uuid, value) }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray
        ) {
            val uuid = ch.uuid.toString().lowercase()
            handler.post { if (g === gatt) handleNotify(uuid, value) }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int
        ) {
            handler.post { onWriteCallback(g, status) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            val uuid = d.characteristic.uuid.toString().lowercase()
            handler.post { onDescriptorCallback(g, uuid, status) }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            handler.post { onMtuCallback(g, mtu, status) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun onServicesReady(g: BluetoothGatt, status: Int) {
        log("サービス探索完了: status=$status")
        if (targetName == null) {
            targetName = try { g.device?.name } catch (_: Exception) { null }
            if (targetName != null) {
                _state.update { it.copy(deviceName = targetName) }
            }
        }
        chars.clear()
        for (service in g.services) {
            for (ch in service.characteristics) {
                chars[ch.uuid.toString().lowercase()] = ch
            }
        }
        log("サービス: ${g.services.joinToString(", ") { it.uuid.toString().substring(4, 8) }}")
        if (chars[Protocol.CHAR_WRITE] == null || chars[Protocol.CHAR_NOTIFY] == null) {
            log("警告: FEE2/FEE3 が見つかりません。対応していない機種の可能性があります。")
            setStatus("この機種は対応プロトコルではない可能性があります")
            return
        }
        for (uuid in Protocol.NOTIFY_CHARS) {
            if (chars.containsKey(uuid)) enqueue(Op.Notify(uuid))
        }
        enqueue(Op.Read(Protocol.CHAR_MANUFACTURER, "メーカー名"))
        enqueue(Op.Write(Protocol.Cmd.VERSION_STRING, byteArrayOf(0), "プロトコルバージョン照会"))
        handler.postDelayed({
            if (!ready && gatt != null) markReady("バージョン判定タイムアウト")
        }, 6000)
    }

    private fun onReadCallback(g: BluetoothGatt, uuid: String, value: ByteArray, status: Int) {
        if (g !== gatt) return
        lastGattActivityAt = System.currentTimeMillis()
        if (currentOp is Op.Read && (currentOp as Op.Read).label == "接続確認") {
            pingInFlight = false
            if (status != BluetoothGatt.GATT_SUCCESS) {
                val fail = (currentOp as Op.Read).onFailure
                finishOp(currentOpGen)
                fail?.invoke()
                return
            }
        }
        if (consumeStale("read:$uuid")) return
        val op = currentOp
        handleRead(uuid, value, status)
        if (op is Op.Read && op.uuid == uuid) finishOp(currentOpGen)
    }

    private fun onWriteCallback(g: BluetoothGatt, status: Int) {
        if (g !== gatt) return
        lastGattActivityAt = System.currentTimeMillis()
        if (status != BluetoothGatt.GATT_SUCCESS) log("書き込み失敗: status=$status")
        if (consumeStale("write")) return
        // NO_RESPONSE writes are advanced by the timer only.
        if (currentWriteType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) return
        val step = pendingWriteStep
        if (step < 0) return
        pendingWriteStep = -1
        val gen = currentOpGen
        handler.postDelayed({ continueWrite(gen, step) }, 20)
    }

    private fun onDescriptorCallback(g: BluetoothGatt, uuid: String, status: Int) {
        if (g !== gatt) return
        if (consumeStale("notify:$uuid")) return
        val op = currentOp
        if (op is Op.Notify && op.uuid == uuid) finishOp(currentOpGen)
    }

    private fun onMtuCallback(g: BluetoothGatt, mtu: Int, status: Int) {
        if (g !== gatt) return
        log("MTU: $mtu status=$status")
        if (status == BluetoothGatt.GATT_SUCCESS) {
            val usable = minOf(mtu, 250) - 3
            chunkSize = usable - (usable % 4)
            if (chunkSize < 20) chunkSize = 20
        }
        if (consumeStale("mtu")) return
        if (currentOp is Op.Mtu) {
            if (!ready) markReady("MTU確定")
            finishOp(currentOpGen)
        }
    }

    private fun markReady(reason: String) {
        if (ready) return
        ready = true
        val address = targetAddress
        if (address != null) {
            Prefs.rememberDevice(address, targetName)
            _state.update {
                it.copy(rememberedAddress = address, rememberedName = targetName)
            }
        }
        _state.update {
            it.copy(
                conn = ConnState.READY,
                protocolVersion = protocolVersion,
                statusMessage = null
            )
        }
        log("準備完了: $reason / protocol=$protocolVersion chunk=$chunkSize")
        ensureKeepAlive()
        WatchService.refreshNotification(appContext)
        // Core first: time sync, then dashboard data, then queued notifications.
        if (Prefs.settings.value.autoTimeSync) syncTime()
        refreshData()
        flushPendingNotifications()
        flushPendingRing()
    }

    // ---- GATT op queue ----

    private fun enqueue(op: Op) {
        opQueue.addLast(op)
        pumpQueue()
    }

    @SuppressLint("MissingPermission")
    private fun pumpQueue() {
        if (opBusy) return
        val g = gatt ?: return
        val op = opQueue.removeFirstOrNull() ?: return
        opBusy = true
        currentOp = op
        val gen = ++opGeneration
        currentOpGen = gen
        opTimeout?.let { handler.removeCallbacks(it) }
        val timeout = Runnable {
            if (gen != currentOpGen || !opBusy) return@Runnable
            log("GATT操作タイムアウト、次の操作へ進みます")
            staleKey(op)?.let { key ->
                staleCallbacks[key] = (staleCallbacks[key] ?: 0) + 1
            }
            currentWrite = null
            pendingWriteStep = -1
            currentOp = null
            opBusy = false
            if (op is Op.Mtu && !ready) markReady("MTUタイムアウト")
            // Notify the owner (notification re-queue / ring retry /
            // zombie ping) instead of silently losing the operation.
            when (op) {
                is Op.Write -> try { op.onFailure?.invoke() } catch (_: Exception) {}
                is Op.Read -> try { op.onFailure?.invoke() } catch (_: Exception) {}
                else -> {}
            }
            pumpQueue()
        }
        opTimeout = timeout
        handler.postDelayed(timeout, 4000)

        when (op) {
            is Op.Notify -> {
                val ch = chars[op.uuid]
                if (ch == null) { finishOp(gen); return }
                g.setCharacteristicNotification(ch, true)
                val desc = ch.getDescriptor(UUID.fromString(Protocol.CCCD))
                if (desc == null) { finishOp(gen); return }
                val value =
                    if (ch.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0)
                        BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    else
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeDescriptor(desc, value)
                } else {
                    @Suppress("DEPRECATION")
                    desc.value = value
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(desc)
                }
            }
            is Op.Read -> {
                val ch = chars[op.uuid]
                if (ch == null) { finishOp(gen); return }
                if (!g.readCharacteristic(ch)) finishOp(gen)
            }
            is Op.Write -> {
                currentWrite = Protocol.packet(op.command, op.payload, chunkSize)
                currentWriteOffset = 0
                writeStep = 0
                pendingWriteStep = -1
                log("WRITE ${op.label}: ${Protocol.hex(currentWrite)}")
                continueWrite(gen, 0)
            }
            Op.Mtu -> {
                log("MTU 512 を要求")
                if (!g.requestMtu(512)) {
                    if (!ready) markReady("MTU要求失敗")
                    finishOp(gen)
                }
            }
        }
    }

    /**
     * Sends the next chunk. [gen]/[step] identify the one driver allowed
     * to advance; stale timers / duplicate callbacks are no-ops.
     */
    @SuppressLint("MissingPermission")
    private fun continueWrite(gen: Int, step: Int) {
        if (gen != currentOpGen || step != writeStep) return
        val data = currentWrite
        if (data == null || currentWriteOffset >= data.size) {
            val done = (currentOp as? Op.Write)?.onDone
            currentWrite = null
            finishOp(gen)
            done?.invoke()
            return
        }
        val g = gatt
        val ch = chars[Protocol.CHAR_WRITE]
        if (g == null || ch == null) {
            val fail = (currentOp as? Op.Write)?.onFailure
            currentWrite = null
            finishOp(gen)
            try { fail?.invoke() } catch (_: Exception) {}
            return
        }
        val len = minOf(chunkSize, data.size - currentWriteOffset)
        val chunk = data.copyOfRange(currentWriteOffset, currentWriteOffset + len)
        ch.writeType = when {
            protocolVersion == "V1" &&
                ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0 ->
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 ->
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            else -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        currentWriteType = ch.writeType
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(ch, chunk, ch.writeType) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            ch.value = chunk
            @Suppress("DEPRECATION")
            g.writeCharacteristic(ch)
        }
        if (!ok) {
            log("writeCharacteristic失敗")
            val fail = (currentOp as? Op.Write)?.onFailure
            currentWrite = null
            finishOp(gen)
            try { fail?.invoke() } catch (_: Exception) {}
            return
        }
        currentWriteOffset += len
        writeStep = step + 1
        if (ch.writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) {
            handler.postDelayed({ continueWrite(gen, step + 1) }, 60)
        } else {
            pendingWriteStep = step + 1
        }
    }

    private fun finishOp(gen: Int) {
        if (gen != currentOpGen || !opBusy) return
        opTimeout?.let { handler.removeCallbacks(it) }
        opTimeout = null
        currentOp = null
        pendingWriteStep = -1
        opBusy = false
        handler.post { pumpQueue() }
    }

    // ---- commands (public API; safe to call from any thread) ----

    private fun sendCommand(
        command: Int, payload: ByteArray?, label: String,
        onDone: (() -> Unit)? = null, onFailure: (() -> Unit)? = null
    ): Boolean {
        if (gatt == null || !ready) return false
        enqueue(Op.Write(command, payload, label, onDone, onFailure))
        return true
    }

    private fun readChar(uuid: String, label: String) {
        if (gatt == null) return
        enqueue(Op.Read(uuid, label))
    }

    fun syncTime() {
        handler.post {
            if (!ready) {
                log("時刻同期: 未接続のためスキップ")
                return@post
            }
            val sentAt = System.currentTimeMillis()
            val ok = sendCommand(
                Protocol.Cmd.SYNC_TIME, Protocol.syncTimePayload(), "時刻同期"
            ) {
                Prefs.lastSyncMillis = sentAt
                _state.update { it.copy(lastSyncMillis = sentAt) }
                log("時刻同期完了")
            }
            if (ok) {
                val offset = TimeZone.getDefault().getOffset(sentAt) / 1000
                sendCommand(Protocol.Cmd.TIMEZONE, Protocol.timezonePayload(offset), "タイムゾーン")
            }
        }
    }

    fun refreshData() {
        handler.post {
            if (!ready) return@post
            readChar(Protocol.CHAR_BATTERY, "バッテリー")
            readChar(Protocol.CHAR_STEP, "歩数")
            sendCommand(Protocol.Cmd.DEVICE_INFO, byteArrayOf(0), "デバイス情報")
            sendCommand(Protocol.Cmd.VERSION_STRING, byteArrayOf(1), "ファームウェア")
        }
    }

    fun findWatch() {
        handler.post {
            if (sendCommand(Protocol.Cmd.FIND_DEVICE, null, "探す")) {
                setStatus("ウォッチを振動させています")
            } else setStatus("未接続です")
        }
    }

    fun bond() {
        handler.post {
            if (!ready) {
                setStatus("未接続です")
                return@post
            }
            log("ボンド送信（ウォッチ側で確認が出たら許可してください）")
            sendCommand(Protocol.Cmd.BOND, Protocol.bondPayload(Prefs.bondTimeMillis()), "ボンド")
            setStatus("ボンド要求を送信しました")
        }
    }

    fun measureHeartRate(start: Boolean) {
        handler.post {
            val ok = sendCommand(
                Protocol.Cmd.HR_ONCE, byteArrayOf(if (start) 0 else -1),
                if (start) "心拍測定開始" else "心拍測定停止"
            )
            if (ok) _state.update { it.copy(measuringHr = start) }
            else setStatus("未接続です")
        }
    }

    fun measureSpo2(start: Boolean) {
        handler.post {
            val ok = sendCommand(
                Protocol.Cmd.SPO2, byteArrayOf(if (start) 0 else -1),
                if (start) "SpO2測定開始" else "SpO2測定停止"
            )
            if (ok) _state.update { it.copy(measuringSpo2 = start) }
            else setStatus("未接続です")
        }
    }

    fun fetchSleep() {
        handler.post {
            if (!sendCommand(Protocol.Cmd.SLEEP_TODAY, null, "睡眠")) setStatus("未接続です")
        }
    }

    /**
     * Sends a notification to the watch now, or queues it (persisted)
     * while disconnected. After the message write completes, the watch
     * is rung with the find-watch command (cmd 97) when the
     * 通知時にウォッチを鳴らす setting is on. A failed write re-queues
     * the notification instead of losing it (v1.2.1). Every outcome is
     * written to the persisted history.
     */
    fun sendWatchNotification(
        type: Int,
        text: String,
        appLabel: String,
        isTest: Boolean = false,
        arrivedAtMillis: Long = System.currentTimeMillis()
    ) {
        handler.post {
            val id = ++nextNotificationId
            recordHistory(id, appLabel, text, arrivedAtMillis, "転送中")
            deliverNotification(
                QueuedNotification(id, type, text, appLabel, arrivedAtMillis),
                isTest, fromQueue = false
            )
        }
    }

    private fun deliverNotification(
        item: QueuedNotification, isTest: Boolean, fromQueue: Boolean
    ) {
        if (ready) {
            val ok = sendCommand(
                Protocol.Cmd.MESSAGE,
                Protocol.messagePayload(item.type, item.text),
                "通知転送(${item.appLabel})",
                onDone = {
                    if (fromQueue) {
                        pendingNotifications.removeAll { it.id == item.id }
                        persistQueue()
                    }
                    // Diagnostic (v1.2.2): last phone notification that
                    // actually reached the watch (test sends excluded).
                    if (!isTest) {
                        Prefs.recordNotificationForwarded(System.currentTimeMillis())
                    }
                    val outcome = maybeRingAfterNotification(
                        item.appLabel, item.queuedAt, isTest
                    )
                    updateHistory(item.id, outcome)
                },
                onFailure = {
                    log("通知送信失敗のため保留に戻します: ${item.appLabel}")
                    updateHistory(item.id, "保留中（送信失敗・再送待ち）")
                    enqueuePending(item)
                    maybeAutoReconnect(immediate = true)
                }
            )
            if (!ok) {
                updateHistory(item.id, "保留中（未接続）")
                enqueuePending(item)
                maybeAutoReconnect(immediate = true)
            }
        } else {
            updateHistory(item.id, "保留中（未接続）")
            log("通知を保留（未接続）: ${item.appLabel}")
            enqueuePending(item)
            maybeAutoReconnect(immediate = true)
        }
    }

    private fun enqueuePending(item: QueuedNotification) {
        val now = System.currentTimeMillis()
        // Expire old entries loudly (history), never silently.
        val expired = pendingNotifications.filter { now - it.queuedAt > QUEUE_EXPIRY_MILLIS }
        expired.forEach { updateHistory(it.id, "失敗（保留期限切れ）") }
        pendingNotifications.removeAll(expired)
        if (pendingNotifications.none { it.id == item.id }) {
            pendingNotifications.addLast(item)
        }
        while (pendingNotifications.size > QUEUE_MAX) {
            val dropped = pendingNotifications.removeFirst()
            updateHistory(dropped.id, "失敗（保留上限で破棄）")
            log("保留上限のため古い通知を破棄: ${dropped.appLabel}")
        }
        persistQueue()
    }

    private fun persistQueue() {
        try {
            Prefs.queueRaw = NotificationStore.encodeQueue(pendingNotifications.toList())
        } catch (_: Exception) {}
    }

    /**
     * Decides and schedules the post-notification ring; returns the
     * history outcome label. A ring blocked by a transient disconnect
     * is kept as [pendingRing] and fired on the next ready connection
     * (within [PENDING_RING_FRESH_MILLIS]) instead of being lost.
     */
    private fun maybeRingAfterNotification(
        appLabel: String,
        arrivedAtMillis: Long,
        isTest: Boolean
    ): String {
        val settings = Prefs.settings.value
        val decision = ringPolicy.decide(
            enabled = settings.ringOnNotification,
            arrivedAtMillis = arrivedAtMillis,
            forwardedAtMillis = System.currentTimeMillis(),
            isTest = isTest
        )
        return when (decision) {
            RingDecision.SKIP_DISABLED -> {
                log("通知後の鳴動: 設定オフのため鳴らしません ($appLabel)")
                "転送のみ（鳴動オフ）"
            }
            RingDecision.SKIP_STALE -> {
                log("通知後の鳴動: 古い保留通知のため鳴らしません ($appLabel)")
                "転送のみ（古い保留通知）"
            }
            RingDecision.SKIP_COALESCED -> {
                log("通知後の鳴動: 短時間に鳴らしたためまとめました ($appLabel)")
                "転送のみ（直前に鳴動済み）"
            }
            RingDecision.RING -> {
                val count = settings.ringRepeatCount.coerceIn(1, 3)
                log("通知後にウォッチを鳴らします（探す×$count）: $appLabel")
                scheduleRing(appLabel, count, attempt = 0)
                "転送＋鳴動"
            }
        }
    }

    private fun scheduleRing(appLabel: String, count: Int, attempt: Int) {
        val generation = ringGeneration
        for (i in 0 until count) {
            val delay = RingAfterNotificationPolicy.RING_DELAY_MILLIS +
                i * RingAfterNotificationPolicy.REPEAT_INTERVAL_MILLIS
            handler.postDelayed({
                if (generation != ringGeneration || !ready) {
                    // Transient disconnect: keep for next connection.
                    pendingRing = PendingRing(appLabel, count, System.currentTimeMillis())
                    log("通知後の鳴動を保留（切断中・再接続時に鳴らします）: $appLabel")
                    return@postDelayed
                }
                val sent = sendCommand(
                    Protocol.Cmd.FIND_DEVICE, null,
                    "通知後の探す (${i + 1}/$count)",
                    onDone = { log("通知後の探すを送信 (${i + 1}/$count): $appLabel") },
                    onFailure = {
                        if (attempt < 1) {
                            log("通知後の探す失敗: 2秒後に再試行 ($appLabel)")
                            handler.postDelayed(
                                { scheduleRing(appLabel, 1, attempt + 1) }, 2_000
                            )
                        } else {
                            pendingRing =
                                PendingRing(appLabel, 1, System.currentTimeMillis())
                            log("通知後の探す再失敗: 再接続時に鳴らします ($appLabel)")
                        }
                    }
                )
                if (!sent) {
                    pendingRing = PendingRing(appLabel, count, System.currentTimeMillis())
                    log("通知後の鳴動を保留（未接続）: $appLabel")
                }
            }, delay)
        }
    }

    /** Fires a ring that was blocked by a disconnect, if still fresh. */
    private fun flushPendingRing() {
        val ring = pendingRing ?: return
        pendingRing = null
        if (System.currentTimeMillis() - ring.atMillis > PENDING_RING_FRESH_MILLIS) {
            log("保留していた鳴動は古いため破棄: ${ring.appLabel}")
            return
        }
        if (!Prefs.settings.value.ringOnNotification) return
        log("保留していた通知後鳴動を実行: ${ring.appLabel}")
        scheduleRing(ring.appLabel, ring.count, attempt = 0)
    }

    // ---- history (every decision, persisted) ----

    fun recordHistory(
        id: Long, appLabel: String, text: String, atMillis: Long, outcome: String
    ) {
        _forwarded.update {
            (listOf(NotificationHistoryEntry(id, appLabel, text, atMillis, outcome)) + it)
                .take(HISTORY_MAX)
        }
        persistHistory()
    }

    /** Records an exclusion, coalescing repeats of the same app+reason. */
    fun recordExclusion(appLabel: String, text: String, reason: FilterReason) {
        handler.post {
            val key = "$appLabel|${reason.name}"
            val now = System.currentTimeMillis()
            if (now - (recentExclusions[key] ?: 0L) < 60_000) return@post
            recentExclusions[key] = now
            recordHistory(++nextNotificationId, appLabel, text, now, reason.label)
            log("通知を除外: $appLabel ${reason.label}")
        }
    }

    private fun updateHistory(id: Long, outcome: String) {
        _forwarded.update { list ->
            list.map { if (it.id == id) it.copy(outcome = outcome) else it }
        }
        persistHistory()
    }

    private fun persistHistory() {
        try {
            Prefs.historyRaw = NotificationStore.encodeHistory(_forwarded.value)
        } catch (_: Exception) {}
    }

    private fun flushPendingNotifications() {
        val now = System.currentTimeMillis()
        val expired = pendingNotifications.filter { now - it.queuedAt > QUEUE_EXPIRY_MILLIS }
        expired.forEach { updateHistory(it.id, "失敗（保留期限切れ）") }
        pendingNotifications.removeAll(expired)
        persistQueue()
        val items = pendingNotifications.toList()
        if (items.isNotEmpty()) log("保留していた通知 ${items.size} 件を送信")
        // Entries stay in the persisted queue until their write
        // succeeds (deliverNotification removes them), so a disconnect
        // mid-flush cannot lose them.
        items.forEach { deliverNotification(it, isTest = false, fromQueue = true) }
    }

    // ---- incoming data ----

    private fun handleRead(uuid: String, value: ByteArray, status: Int) {
        log("READ結果 ${uuid.substring(4, 8)} status=$status: ${Protocol.hex(value)}")
        when (uuid) {
            Protocol.CHAR_BATTERY -> if (value.isNotEmpty()) {
                val pct = value[0].toInt() and 0xFF
                Prefs.lastBattery = pct
                _state.update { it.copy(battery = pct) }
            }
            Protocol.CHAR_STEP -> Protocol.parseStep(value)?.let { step ->
                _state.update { it.copy(steps = step) }
            }
            Protocol.CHAR_MANUFACTURER -> {
                val s = String(value, Charsets.UTF_8).trim { it <= ' ' }
                log("メーカー文字列: $s")
                onProtocolString(s)
            }
        }
    }

    private fun onProtocolString(s: String) {
        if (ready) return
        protocolVersion = when (s) {
            "MOYOUNG-V2" -> "V2"
            "MOYOUNG-V3" -> "V3"
            else -> "V1"
        }
        log("プロトコル判定: $protocolVersion ($s)")
        if (protocolVersion == "V1") {
            chunkSize = 20
            markReady("V1")
        } else if (!mtuRequested) {
            mtuRequested = true
            enqueue(Op.Mtu)
        }
    }

    private fun handleNotify(uuid: String, value: ByteArray) {
        lastGattActivityAt = System.currentTimeMillis()
        when (uuid) {
            Protocol.CHAR_STEP -> {
                Protocol.parseStep(value)?.let { step ->
                    _state.update { it.copy(steps = step) }
                }
            }
            Protocol.CHAR_HEART_RATE -> {
                if (value.size >= 2) {
                    val bpm = value[1].toInt() and 0xFF
                    if (bpm > 0) _state.update { it.copy(heartRate = bpm) }
                }
            }
            Protocol.CHAR_BATTERY -> {
                if (value.isNotEmpty()) {
                    val pct = value[0].toInt() and 0xFF
                    Prefs.lastBattery = pct
                    _state.update { it.copy(battery = pct) }
                }
            }
            Protocol.CHAR_ECG1, Protocol.CHAR_ECG2, Protocol.CHAR_4A02, Protocol.CHAR_HS ->
                log("通知 ${uuid.substring(4, 8)}: ${Protocol.hex(value)}")
            else -> {
                val packets = reassembler.feed(value)
                if (packets.isEmpty()) {
                    log("通知 ${uuid.substring(4, 8)} (断片): ${Protocol.hex(value)}")
                } else {
                    packets.forEach { handlePacket(it) }
                }
            }
        }
    }

    private fun handlePacket(packet: ByteArray) {
        if (packet.size < 5) return
        val cmd = packet[4].toInt() and 0xFF
        val payload = packet.copyOfRange(5, packet.size)
        log("受信 cmd=0x%02x: %s".format(cmd, Protocol.hex(payload)))
        when (cmd) {
            Protocol.Cmd.SLEEP_TODAY -> Protocol.parseSleep(payload)?.let { sleep ->
                _state.update { it.copy(sleep = sleep) }
            }
            Protocol.Cmd.HISTORY -> {
                if (payload.isNotEmpty()) {
                    val day = payload[0].toInt() and 0xFF
                    val rest = payload.copyOfRange(1, payload.size)
                    if (day <= 2) {
                        Protocol.parseStep(rest)?.let { step ->
                            _state.update { it.copy(steps = step) }
                        }
                    } else {
                        Protocol.parseSleep(rest)?.let { sleep ->
                            _state.update { it.copy(sleep = sleep) }
                        }
                    }
                }
            }
            Protocol.Cmd.VERSION_STRING -> {
                if (payload.size >= 2) {
                    val sub = payload[0].toInt() and 0xFF
                    val s = String(payload, 1, payload.size - 1, Charsets.UTF_8)
                        .trim { it <= ' ' }
                    when (sub) {
                        0 -> onProtocolString(s)
                        1 -> _state.update { it.copy(firmware = s) }
                        else -> log("バージョン文字列 sub=$sub: $s")
                    }
                }
            }
            Protocol.Cmd.DEVICE_INFO -> {
                if (payload.isNotEmpty() && payload[0].toInt() == 0) {
                    Protocol.parseDeviceInfo(payload)?.let { info ->
                        _state.update { it.copy(deviceInfo = info) }
                    }
                }
            }
            Protocol.Cmd.HR_ONCE -> if (payload.isNotEmpty()) {
                val bpm = payload[0].toInt() and 0xFF
                if (bpm > 0) {
                    _state.update { it.copy(heartRate = bpm, measuringHr = false) }
                }
            }
            Protocol.Cmd.HR_DYNAMIC -> {
                if (payload.isNotEmpty()) {
                    val v = payload[0].toInt() and 0xFF
                    if (v in 1..254) _state.update { it.copy(heartRate = v) }
                }
            }
            Protocol.Cmd.SPO2 -> if (payload.isNotEmpty()) {
                val pct = payload[0].toInt() and 0xFF
                if (pct > 0) {
                    _state.update { it.copy(spo2 = pct, measuringSpo2 = false) }
                }
            }
            Protocol.Cmd.BOND -> {
                log("ボンド応答: ${Protocol.hex(payload)}")
                setStatus("ボンド応答を受信しました")
            }
            Protocol.Cmd.FIND_PHONE -> {
                log("ウォッチから「スマホを探す」要求")
                vibratePhone()
            }
            Protocol.Cmd.SYNC_TIME -> log("時刻同期への応答")
            Protocol.Cmd.FIND_DEVICE -> log("探すコマンドへの応答")
            else -> log("未解釈コマンド 0x%02x".format(cmd))
        }
    }

    private fun vibratePhone() {
        try {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
                val vm = appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE)
                    as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.vibrate(
                VibrationEffect.createWaveform(longArrayOf(0, 400, 200, 400, 200, 600), -1)
            )
        } catch (_: Exception) {}
    }

    // v1.2.1 reliability constants.
    private const val QUEUE_MAX = 20
    private const val QUEUE_EXPIRY_MILLIS = 30 * 60_000L
    private const val HISTORY_MAX = 30
    private const val ZOMBIE_IDLE_MILLIS = 90_000L
    private const val SETUP_TIMEOUT_MILLIS = 30_000L
    private const val PENDING_RING_FRESH_MILLIS = 5 * 60_000L
}
