# Giữ nguyên bộ giải mã FFmpeg (gọi qua JNI nên R8 không tự nhận ra)
-keep class androidx.media3.decoder.** { *; }
-keepclasseswithmembernames class * { native <methods>; }
-dontwarn org.jellyfin.**

# Bộ TLS dự phòng BouncyCastle: được nạp bằng reflection nên phải giữ nguyên
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn org.slf4j.**
-dontwarn java.lang.management.**
-dontwarn sun.security.**
-ignorewarnings
