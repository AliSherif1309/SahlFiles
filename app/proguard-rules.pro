# Sahl Files R8 / ProGuard rules
-dontwarn org.apache.commons.compress.**
-dontwarn org.tukaani.xz.**
-dontwarn com.github.junrar.**
-dontwarn net.lingala.zip4j.**
-dontwarn org.slf4j.**
-dontwarn javax.naming.**
-dontwarn java.lang.management.**

# Keep Shizuku reflection (Sh.kt calls Shizuku.newProcess reflectively)
-keep class rikka.shizuku.** { *; }
-keep interface rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }

# Keep Android components & custom views referenced from XML/Manifest
-keep public class com.sahl.files.SahlCrashActivity
-keep public class com.sahl.files.UnionProvider
-keep public class com.sahl.files.UpdateCheckReceiver
-keep public class com.sahl.files.AutoClean
