# Rules are limited to what R8 cannot see. Bouncy Castle (X25519, ChaCha20-Poly1305) and the
# :core:contracts implementations are referenced directly from code, and JSON is read through the
# kotlinx.serialization element API, so none of them need keep rules. Nothing is loaded by
# reflection or ServiceLoader.

# liborbit_microfrontend binds by class and method name.
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# LiteRT's native library looks up its Java classes, fields and methods by name.
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**

# protobuf-javalite reads generated message fields by reflection.
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite {
    <fields>;
}
