# Consumer ProGuard rules for Abrova Push SDK
-keep class ir.abrova.push.sdk.** { *; }

# Keep PN Protocol classes
-keep class ir.abrova.protocol.** { *; }

# Coil image loading library
-dontwarn coil.**
-keep class coil.** { *; }
-dontwarn coil.bitmap.**

# The connection library finds its logger and its network modules by name: without this an app with R8 never connects
# ("Error locating the logging class")
-keep class org.eclipse.paho.client.mqttv3.** { *; }
-dontwarn org.eclipse.paho.client.mqttv3.**

# Gson reads generic types from TypeToken subclasses; R8 (full mode, the default since AGP 8) removes them
-keepattributes Signature, InnerClasses, EnclosingMethod, *Annotation*
-keep,allowobfuscation,allowshrinking class com.google.gson.reflect.TypeToken
-keep,allowobfuscation,allowshrinking class * extends com.google.gson.reflect.TypeToken
