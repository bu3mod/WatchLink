# WatchLink

Unofficial smartwatch companion for Dare Fit / MOYOUNG-protocol watches:
notification forwarding (with an extra find-watch ring so you notice it),
time sync, MAC-address connection, and aggressive background persistence for
Xiaomi/Samsung battery management. It never connects to the vendor's
servers — the app does not even declare the INTERNET permission.
Licensed under the [MIT License](LICENSE).

非公式スマートウォッチ接続アプリ（実用版）。Dare Fit / MOYOUNGプロトコルの
ウォッチ向けに、通知転送と時刻同期を中心とした日常使いのコンパニオンです。
テスト用アプリ「WatchLink 非公式」（dev.darefit.unofficial）とは別アプリで、
並べてインストールできます。

## 方針

- **本家サーバーに一切接続しません。** `android.permission.INTERNET` 自体を
  宣言しておらず、ネットワークコード・解析・広告SDKもありません。
  Bluetooth（BLE）とスマホ内の処理だけで動きます。
- UIは v1.3.0 で Liquid Glass 風に刷新（下記）。テーマ基盤は
  Material 3 Expressive（MaterialExpressiveTheme /
  MotionScheme.expressive / dynamic color）。
- プロトコルはクリーンルーム実装（GATTキューの競合修正込み）。
  互換性のためのプロトコル事実（UUID・パケット形式・コマンド番号）のみを
  再現し、コードは全てオリジナルです。本家アプリのコード・アセットは
  含みません。

## 機能

- 通知転送: NotificationListenerService でスマホの通知をウォッチへ。
  アプリ名＋タイトル＋本文、重複・最低重要度・グループサマリ等の除外、
  アプリごとのON/OFF、未接続時は保留（永続化・最大20件/30分）して接続後に
  送信。リスナー復帰時は直近5分の未転送通知をキャッチアップ。接続が
  無言で死んだ場合（ゾンビGATT）はpingで検出して再接続。全通知の
  結果（転送＋鳴動/転送のみ/除外理由/保留/失敗）を履歴に表示。
- 通知時に鳴らす（v1.2.0）: ウォッチ自体の通知バイブは気づきにくいため、
  通知転送の書き込み完了後に「時計を探す」（cmd 97）を送って鳴らす。
  設定「通知時にウォッチを鳴らす」（デフォルトON）と鳴らす回数1〜3回
  （デフォルト1回、4秒間隔）。連続通知は5秒に1回へまとめ、到着から
  5分を超えた保留通知は鳴らさずに転送のみ。重複・除外された通知は
  鳴らない。テスト通知は設定ONなら常時鳴る（検証用）。
- 時刻同期: 接続のたびに自動同期（設定でOFF可）、手動ボタン、
  スマホの時刻/タイムゾーン変更時にも再同期。最終同期時刻を表示。
- 接続管理（v1.1.0）: スキャンはせず、設定で入力したBluetooth MACアドレスへ
  直接接続（小文字/ハイフン/区切りなし入力を正規化、v1.0.0で保存した
  アドレスは自動移行）。直接接続20秒タイムアウト→autoConnect待機接続に
  フォールバックし、圏内に戻ればBluetoothスタックが自動でつなぎます。
  BLUETOOTH_SCAN・位置情報権限は不要になりました。
- バックグラウンド常駐（v1.1.0）: Xiaomi/Samsungの強いバッテリー管理対策として
  多層化 — フォアグラウンドサービス（connectedDevice、START_STICKY、
  60秒ウォッチドッグ）、タスク削除時の即時再起動＋AlarmManager復帰、
  ブート/アプリ更新時の復帰、WorkManager 15分ごとの復活チェック、
  通知リスナーの自動再バインド、バッテリー最適化除外のワンタップ要求、
  メーカー判定付き設定ガイド（Xiaomi自動起動/制限なし、Samsung制限なし/
  スリープさせないアプリ）。ユーザーが切断・OFFした場合は一切復活させません。
  WorkManagerはFGSが殺された場合の最後の砦として採用（依存は小さい）。
- ダッシュボード: バッテリー、歩数/距離/カロリー、心拍・SpO2測定、
  睡眠、デバイス/ファームウェア情報、探す（振動）、スマホを探す対応。
- 初回セットアップのチェックリスト（Bluetooth許可→通知アクセス→MAC入力→バッテリー最適化除外）。

## ビルド

GitHub Actions（`.github/workflows/build.yml`）で push / PR /
手動実行のたびに単体テスト＋release APKビルド＋dex/マニフェスト検証を
行い、APKをアーティファクトとしてアップロードします。
`v*` タグを打つとAPK付きのGitHub Releaseを作成します。

ローカルビルドには JDK 17 と Android SDK（platform 37）が必要です。
`gradle-wrapper.jar` はリポジトリに含めていないため、初回は
Gradle 9.3.1 を入れてラッパーを生成するか、そのまま `gradle` を
直接実行してください（Android Studioで開いても可）。

```
gradle wrapper --gradle-version 9.3.1   # 初回のみ（任意）
./gradlew :app:testDebugUnitTest :app:assembleRelease
# または
gradle :app:testDebugUnitTest :app:assembleRelease
```

AGP 9.1.1 / Kotlin 2.4.20 / compileSdk 37 / targetSdk 36 / minSdk 26 /
Compose BOM 2026.11.01（material3 1.5.0）。
releaseはminify+リソース縮小、debugキー署名（サイドロード用）。

## 検証状況

通知転送は実機ウォッチで確認済みです（2026-12-21、v1.2.3）。
時刻同期・鳴動・ダッシュボード等の実機確認は継続中です。
Xiaomi/Samsung実機での常駐生存は未検証です（対策は実装済み、要実機確認）。
ボンド要否は機種依存で、本家アプリとペアリング済みの個体ではウォッチ側で
再ペアリング確認が出る／拒否される可能性があります。

## ライセンス

[MIT License](LICENSE)

## 変更履歴

- **v1.3.0** (2026-12-26): Liquid Glass風UIに全面刷新（機能は不変）。
  レイヤードなグラデーション＋カラーブロブ背景の上をコンテンツが
  スクロールし、浮遊するガラスのトップバー／タブバーが背景を実際に
  ぼかす（コンテンツをGraphicsLayerに記録してRenderEffectでぼかし、
  API 31+）。タブ選択は屈折レンズとしてスプリングで移動し、API 33+では
  AGSL RuntimeShaderがレンズ内の背景を拡大・屈折させる（API 31–32は
  拡大描画、API 30以下は半透明ティントにフォールバック）。全カード／
  ボタン／スイッチ／チップにスペキュラ縁（左上から光る1dpグラデーション
  枠＋内側ハイライト）、指に追従するハイライト、押下時の膨らみ
  （リップルの代わり）、スイッチのつまみの膨らみ、タブバーのドラッグ＋
  伸縮を実装。旧バージョンのRelease/APKはそのまま残ります。

- **v1.2.3** (2026-12-21): 通知リスナーが一度もバインドされなかった
  根本原因を修正。v1.0.0以来 `NotificationForwarderService` が
  `android:exported="false"` で、システム（別uid）がバインドできず、
  通知アクセス許可済みでも `onListenerConnected` が発火しなかった
  （テスト通知は届くがスマホ通知が一切転送されない状態）。
  `exported="true"` に変更（`BIND_NOTIFICATION_LISTENER_SERVICE`
  権限でシステムのみバインド可）。`tools/check_dex.py` に最終APKの
  マニフェスト検証（exported/権限/intent action）を追加し、
  v1.2.2 APKでは失敗・v1.2.3では合格を確認。
- **v1.2.2** (2026-12-21): 通知リスナーの実接続状態を表示。従来は
  通知アクセスの許可有無しか見ておらず、許可済みでもリスナーが
  死んでいると画面は正常に見えた。通知タブとホームで
  「未許可／許可済みだが未接続／接続中」を区別し、未接続時は
  「リスナーを再接続」ボタン（requestRebind）を表示。アプリを開いた
  ときも自動で再バインドを要求（1分に1回まで）。最後に通知を
  受け取った時刻（フィルタ前）と最後にウォッチへ転送した時刻を
  永続化して表示し、拾う側／送る側のどちらで止まっているか
  切り分けられるようにした。
- **v1.2.1** (2026-12-21): 通知転送の取りこぼし対策（v1.2.0以前から
  あった問題）。保留キューの永続化（最大20件/30分、破棄は履歴に明記）、
  リスナー復帰時のキャッチアップ、ゾンビ接続のping検出＋再接続、
  低重要度通知の転送、同一文面の再送を重複扱いしない、送信失敗時の
  再保留、鳴動まとめ10秒→5秒・古い保留60秒→5分・遅延0.5→1秒、
  結果つき履歴（永続化）。
- **v1.2.0** (2026-12-21): 通知転送後に「時計を探す」を鳴らす機能を追加
  （デフォルトON、回数1〜3回、10秒まとめ、60秒超の保留通知は無音、
  テスト通知でも鳴る）。診断ログに鳴動/まとめ/古い保留の判定を記録。
- **v1.1.2** (2026-12-20): アイコンを `watch_check_24`（時計＋チェック）に
  変更。ランチャー（adaptive icon＋monochrome）、タイトル横の
  ブランドアイコン、通知の小アイコンに適用。
- **v1.1.1** (2026-12-20): v1.1.0の起動クラッシュ修正。原因はR8が
  WorkManagerのRoom生成クラス `WorkDatabase_Impl` の引数なし
  コンストラクタを削除したこと（room-runtime 2.6.1のconsumer ruleが
  コンストラクタを保持しない）。keepルール追加＋
  `tools/check_dex.py` で最終APKのdexを検証（v1.1.0では失敗、
  v1.1.1では合格を確認）。あわせてFGS開始ガード
  （BLUETOOTH_CONNECT未許可時は常駐サービスを始めない、
  startForegroundを早期リターンより前に実行）と、
  クラッシュログ（files/crash.log、診断ログ画面に表示）を追加。
- **v1.1.0**: スキャン廃止・MACアドレス直接接続、
  Xiaomi/Samsung向け常駐対策（FGS＋復帰アラーム＋WorkManager）。
- **v1.0.0**: 初版（スキャン接続、通知転送＋時刻同期）。
