# ProGuard & R8 Obfuscation Rules — Anti-Theft Base (Tightened per AND-12)
# Only keeps Android framework entrypoints, WorkManager workers, FCM, and reflection targets.

-keepattributes *Annotation*
-keepattributes Signature
-keepattributes InnerClasses
-keepattributes EnclosingMethod

# Keep Android entrypoints referenced by AndroidManifest.xml
-keep public class * extends android.app.Activity
-keep public class * extends android.app.Application
-keep public class * extends android.app.Service
-keep public class * extends android.content.BroadcastReceiver
-keep public class * extends android.app.admin.DeviceAdminReceiver
-keep public class * extends android.accessibilityservice.AccessibilityService

# Keep WorkManager workers
-keep public class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Keep Firebase Messaging service entrypoints
-keep public class com.notrack.stealth.remote.StealthFcmService { *; }

# Keep JavaMail (Gmail SMTP) reflection classes
-keep class javax.mail.** { *; }
-keep class com.sun.mail.** { *; }
-keep class javax.activation.** { *; }
-dontwarn javax.mail.**
-dontwarn com.sun.mail.**
-dontwarn javax.activation.**

# Keep Apache Commons Compress (BSDIFF40 delta patcher)
-dontwarn org.apache.commons.compress.**
