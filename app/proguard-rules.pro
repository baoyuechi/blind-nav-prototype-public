# 验证阶段不开启混淆；保留 LiteRT 的 JNI 入口即可
-keep class org.tensorflow.lite.** { *; }
