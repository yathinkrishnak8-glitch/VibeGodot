# VibeGodot ProGuard / R8 rules

# Preserve Godot Engine packages, JNI bridges, and plugin classes
-keep class com.godot.** { *; }
-keep class org.godotengine.** { *; }
-keep class ** extends org.godotengine.godot.plugin.GodotPlugin { *; }

-keepclasseswithmembers class * {
    native <methods>;
}

-keepclasseswithmembers class * {
    public <init>(android.content.Context, android.util.AttributeSet);
}

-keepclasseswithmembers class * {
    public <init>(android.content.Context);
}

# Preserve Android components and app entry points
-keep public class com.vibegodot.app.VibeGodotApp
-keep public class com.vibegodot.app.MainActivity
-keep public class com.vibegodot.app.GodotRunnerActivity
-keep public class com.vibegodot.app.mcp.McpForegroundService

# Ktor CIO & Coroutines (targeted keeps so R8 can tree-shake unused classes)
-keep class io.ktor.server.cio.** { *; }
-keep class io.ktor.server.engine.ApplicationEngineFactory { *; }
-keep class * implements kotlinx.coroutines.internal.MainDispatcherFactory { *; }
-keep class * implements kotlinx.coroutines.CoroutineExceptionHandler { *; }
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keep class kotlin.coroutines.jvm.internal.BaseContinuationImpl { *; }
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod, RuntimeVisibleAnnotations

-dontwarn io.ktor.**
-dontwarn org.slf4j.**
-dontwarn java.lang.instrument.**
-dontwarn java.lang.management.**
-dontwarn sun.misc.**
-dontwarn javax.naming.**
-dontwarn org.eclipse.jetty.**
-dontwarn com.typesafe.config.**
-dontwarn kotlin.reflect.**
-dontwarn org.fusesource.**
