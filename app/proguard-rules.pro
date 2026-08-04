# Cyclink ProGuard Rules

# 保持 WebRTC APM JNI 接口
# -keep class com.cyclink.app.audio.WebRtcAudioProcessor { *; }

# 保持 Timber
-dontwarn org.jetbrains.annotations.**
-keep class timber.log.Timber { *; }

# 保持 Kotlin 协程
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}

# 保持 Compose
-dontwarn androidx.compose.**