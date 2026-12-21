# WatchLink ProGuard/R8 rules.
#
# v1.1.0 crash on open (proven from user stack trace, 2026-12-20):
#   RuntimeException: Unable to get provider
#   androidx.startup.InitializationProvider:
#   NoSuchMethodException: androidx.work.impl.WorkDatabase_Impl.<init> []
# Room instantiates WorkDatabase_Impl reflectively via its no-arg
# constructor. work-runtime 2.10.1 pulls room-runtime 2.6.1, whose
# consumer rule is only `-keep class * extends RoomDatabase` WITHOUT
# keeping <init>, so R8 full mode stripped the constructor (the class
# itself survived). The crash happens in the App Startup provider,
# before any app code runs. Keep the constructors explicitly:
-keep class * extends androidx.room.RoomDatabase { void <init>(); }
-keep class androidx.work.impl.WorkDatabase_Impl { *; }
#
# Other reflective instantiation in this app, audited for v1.1.1:
# - KeepAliveWorker: WorkManager instantiates by class name; its
#   consumer rules already keep ListenableWorker names + constructors.
#   Restated here so a future WorkManager bump cannot silently break it.
-keep class dev.watchlink.app.KeepAliveWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
# - Manifest-declared components (MainActivity, WatchService,
#   NotificationForwarderService, BootReceiver, RestartReceiver) and
#   App Startup initializers are kept by the default Android rules;
#   tools/check_dex.py verifies all of them in the final APK dex.
