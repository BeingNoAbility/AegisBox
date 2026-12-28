# AegisBox R8 / ProGuard Rules

# 1. Preserve JNI native bridge classes and all native method signatures
-keep class io.github.beingnoability.aegisbox.core.NativeUnixSocket { *; }
-keep class io.github.beingnoability.aegisbox.core.NativeDisplayBridge { *; }
-keep class io.github.beingnoability.aegisbox.core.NativeAudioBridge { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# 2. Preserve ConnectBot termlib JNI classes
-keep class org.connectbot.terminal.** { *; }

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
