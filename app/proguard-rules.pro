# ProGuard & R8 Obfuscation Rules for Android System Safety Core

# Preserve Room Database, DAOs and Entities
-keep class androidx.room.** { *; }
-dontwarn androidx.room.**
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }
-keep class com.notrack.stealth.db.** { *; }

# Preserve WorkManager Worker Classes
-keep public class * extends androidx.work.Worker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep public class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class com.notrack.stealth.sync.** { *; }

# Preserve Firebase RTDB & Auth Classes
-keepattributes *Annotation*
-keepattributes Signature
-keepattributes InnerClasses
-keepattributes EnclosingMethod
-keepclassmembers class * {
    @com.google.firebase.database.IgnoreExtraProperties <fields>;
    @com.google.firebase.database.PropertyName <methods>;
    @com.google.firebase.database.PropertyName <fields>;
}

# Preserve Security, Crypto and Envelope Classes
-keep class com.notrack.stealth.security.** { *; }
-keep class com.notrack.stealth.backup.** { *; }
-keep class com.notrack.stealth.update.** { *; }
-keep class com.notrack.stealth.watchdog.** { *; }
-keep class com.notrack.stealth.accessibility.** { *; }
-keep class com.notrack.stealth.location.** { *; }
-keep class com.notrack.stealth.remote.** { *; }
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# Preserve Activities and Services
-keep public class com.notrack.stealth.MainActivity { *; }
-keep public class com.notrack.stealth.StealthService { *; }
-keep public class com.notrack.stealth.StealthApp { *; }
-keep class com.notrack.stealth.config.** { *; }
-keep class com.notrack.stealth.core.** { *; }
-keep class com.notrack.stealth.intruder.** { *; }
-keep class com.notrack.stealth.sim.** { *; }
-keep class com.notrack.stealth.shutdown.** { *; }

# Preserve JavaMail (Gmail SMTP) classes
-keep class javax.mail.** { *; }
-keep class com.sun.mail.** { *; }
-keep class javax.activation.** { *; }
-dontwarn javax.mail.**
-dontwarn com.sun.mail.**
-dontwarn javax.activation.**
