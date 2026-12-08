# Keep Android components referenced in AndroidManifest.xml
-keep class com.halna.voicediary.VoiceDiaryApp { *; }
-keep class com.halna.voicediary.MainActivity { *; }
-keep class com.halna.voicediary.recording.RecordingForegroundService { *; }
-keep class com.halna.voicediary.recording.KeepAliveService { *; }
-keep class com.halna.voicediary.recording.BootCompletedReceiver { *; }
-keep class com.halna.voicediary.recording.UsageSyncReceiver { *; }
-keep class com.halna.voicediary.recording.VolumeShortcutAccessibilityService { *; }
-keep class com.halna.voicediary.recording.QuickRecordTileService { *; }

# Keep crypto helpers intact for predictable stack traces and unit tests
-keep class com.halna.voicediary.security.** { *; }

# Suppress harmless OkHttp optional platform warnings on Android
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
