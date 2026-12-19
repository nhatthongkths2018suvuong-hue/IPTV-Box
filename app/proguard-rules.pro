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

# Các định dạng thêm được DefaultMediaSourceFactory / DefaultDataSource nạp bằng reflection
-keep class androidx.media3.exoplayer.dash.DashMediaSource$Factory { <init>(...); }
-keep class androidx.media3.exoplayer.rtsp.RtspMediaSource$Factory { <init>(...); }
-keep class androidx.media3.datasource.rtmp.RtmpDataSource { <init>(...); }
-keep class androidx.media3.datasource.rtmp.RtmpDataSource$Factory { <init>(...); }
-keep class io.antmedia.rtmp_client.** { *; }
-dontwarn io.antmedia.**
