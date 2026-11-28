# Keep NanoHTTPD server classes
-keep class fi.iki.elonen.** { *; }
-dontwarn fi.iki.elonen.**

# Keep WebView JavascriptInterface methods
-keepattributes *Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep kotlinx.serialization generated serializers and models
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.remotion.gpubridge.model.**$$serializer { *; }
-keepclassmembers class com.remotion.gpubridge.model.** {
    *** Companion;
}
-keepclasseswithmembers class com.remotion.gpubridge.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}
