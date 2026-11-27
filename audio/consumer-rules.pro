# JNI 方法靠 Java_ 前缀按名解析，R8 不能改名或删掉它们。
-keepclasseswithmembernames class com.example.yolo26n.audio.SpatialAudioNative {
    native <methods>;
}
