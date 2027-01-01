# AegisBox R8 / ProGuard Rules

# 1. Preserve JNI native bridge classes, native method signatures, and JNI-invoked callbacks
-keep class io.github.beingnoability.aegisbox.core.NativeUnixSocket { *; }
-keep class io.github.beingnoability.aegisbox.core.NativeDisplayBridge { *; }
-keep class io.github.beingnoability.aegisbox.core.NativeAudioBridge { *; }
-keep interface io.github.beingnoability.aegisbox.core.DisplaySessionCallback { *; }
-keep class * implements io.github.beingnoability.aegisbox.core.DisplaySessionCallback {
    public void onGpuStatus(int, boolean, java.lang.String);
    public void onFrameStats(int, int);
    public void onError(java.lang.String);
    public void onRemoteClipboardChanged(byte[]);
    public void onRemoteCursorPos(int, int);
    public void onExternalInputReleased(int);
}
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# 2. Preserve ConnectBot termlib JNI classes & callbacks
-keep class org.connectbot.terminal.** { *; }
-keep class * implements org.connectbot.terminal.TerminalCallbacks { *; }

# 3. Preserve Android manifest components
-keep class io.github.beingnoability.aegisbox.MainActivity { *; }
-keep class io.github.beingnoability.aegisbox.core.AegisForegroundService { *; }
-keep class io.github.beingnoability.aegisbox.core.BootCompletedReceiver { *; }

# 4. Preserve kotlinx.serialization @Serializable models and generated serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class io.github.beingnoability.aegisbox.core.**$$serializer { *; }
-keepclassmembers class io.github.beingnoability.aegisbox.core.** {
    *** Companion;
}
-keepclasseswithmembers class io.github.beingnoability.aegisbox.core.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# 5. SnakeYAML Engine uses zero-reflection safe loading; suppress optional JDK notices
-dontwarn org.snakeyaml.engine.**
