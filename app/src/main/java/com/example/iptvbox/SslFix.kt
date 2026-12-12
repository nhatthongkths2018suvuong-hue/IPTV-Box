package com.example.iptvbox

import android.content.Context
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.security.KeyStore
import java.security.cert.CertPathValidator
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Android cũ thiếu chứng chỉ gốc mới (Let's Encrypt, Google Trust Services...) nên nhiều trang https không tải được.
 * Android 4.4 còn tắt sẵn TLS 1.2 (nhiều máy chủ bắt buộc). Bổ sung bộ chứng chỉ gốc hiện hành (Mozilla) vào danh sách tin cậy
 * và bật TLS 1.2 (vẫn kiểm tra chứng chỉ đầy đủ, KHÔNG tắt bảo mật). Chỉ chạy trên Android 7.1 trở xuống.
 */
object SslFix {
    private const val MIN_OK_MS = 1735689600000L   // 01/01/2025: đồng hồ nhỏ hơn mốc này chắc chắn là sai
    @Volatile var info: String = ""                // ghi chú chẩn đoán (đưa vào debug.txt)
    @Volatile private var tmRef: X509TrustManager? = null
    @Volatile private var bcF: SSLSocketFactory? = null
    @Volatile private var bcTried = false

    // Bộ TLS dự phòng (BouncyCastle, thuần Java): dùng khi TLS của máy quá cũ không bắt tay được với máy chủ
    // (thiếu bộ mã hoá hiện đại / không có TLS 1.2-1.3). Nạp bằng reflection để không ảnh hưởng nếu thiếu thư viện.
    fun bcFactory(): SSLSocketFactory? {
        if (bcTried) return bcF
        synchronized(this) {
            if (bcTried) return bcF
            try {
                val bc = Class.forName("org.bouncycastle.jce.provider.BouncyCastleProvider")
                    .getDeclaredConstructor().newInstance() as java.security.Provider
                val jsse = Class.forName("org.bouncycastle.jsse.provider.BouncyCastleJsseProvider")
                    .getConstructor(java.security.Provider::class.java).newInstance(bc) as java.security.Provider
                var tm = tmRef
                if (tm == null) {
                    val f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                    f.init(null as KeyStore?)
                    tm = f.trustManagers.filterIsInstance<X509TrustManager>().first()
                }
                val sc = SSLContext.getInstance("TLS", jsse)
                sc.init(null, arrayOf<TrustManager>(tm!!), java.security.SecureRandom())
                bcF = sc.socketFactory
                info += " | bc-tls san sang"
            } catch (e: Throwable) {
                info += " | bc-tls loi: " + e
            }
            bcTried = true
        }
        return bcF
    }

    // Box cũ hay không đồng bộ giờ -> đồng hồ sai -> MỌI chứng chỉ bị coi là "chưa hợp lệ"/"hết hạn".
    // Lấy giờ chuẩn từ tiêu đề "Date" của vài máy chủ http (không cần https). Trả về độ lệch (ms); 0 nếu không lấy được.
    private fun clockSkewMs(): Long {
        val hosts = listOf(
            "http://connectivitycheck.gstatic.com/generate_204",
            "http://clients3.google.com/generate_204",
            "http://www.msftconnecttest.com/connecttest.txt"
        )
        for (u in hosts) {
            try {
                val c = URL(u).openConnection() as HttpURLConnection
                c.instanceFollowRedirects = false
                c.connectTimeout = 3000
                c.readTimeout = 3000
                c.requestMethod = "HEAD"
                val d = try { c.getHeaderFieldDate("Date", 0L) } finally { try { c.disconnect() } catch (e: Exception) {} }
                if (d > MIN_OK_MS) return d - System.currentTimeMillis()
            } catch (e: Exception) {
            }
        }
        return 0L
    }

    // Kiểm tra chuỗi chứng chỉ đầy đủ (PKIX) nhưng tính theo GIỜ CHUẨN thay vì đồng hồ sai của máy.
    // Vẫn xác minh chữ ký, chuỗi tin cậy, hạn dùng; chỉ khác là "bây giờ" lấy từ máy chủ giờ.
    private class DateTm(
        private val anchors: Set<TrustAnchor>,
        private val offsetMs: Long,
        private val accepted: Array<X509Certificate>
    ) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
            throw CertificateException("client certificate not supported")
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            if (chain.isEmpty()) throw CertificateException("empty chain")
            var list = chain.toList()
            // Máy chủ gửi kèm chứng chỉ gốc tự ký thì bỏ nó đi (đã có trong danh sách tin cậy)
            while (list.size > 1 && list.last().subjectX500Principal == list.last().issuerX500Principal) list = list.dropLast(1)
            try {
                val path = CertificateFactory.getInstance("X.509").generateCertPath(list)
                val p = PKIXParameters(anchors)
                p.isRevocationEnabled = false
                p.date = Date(System.currentTimeMillis() + offsetMs)
                CertPathValidator.getInstance("PKIX").validate(path, p)
            } catch (e: CertificateException) {
                throw e
            } catch (e: Exception) {
                throw CertificateException(e.toString(), e)
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = accepted
    }

    private class Tls12Factory(private val d: SSLSocketFactory) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = d.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = d.supportedCipherSuites
        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket = fix(d.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String, port: Int): Socket = fix(d.createSocket(host, port))
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = fix(d.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress, port: Int): Socket = fix(d.createSocket(host, port))
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = fix(d.createSocket(address, port, localAddress, localPort))

        private fun fix(s: Socket): Socket {
            if (s is SSLSocket) {
                try {
                    val want = arrayOf("TLSv1", "TLSv1.1", "TLSv1.2")
                    val ok = want.filter { it in s.supportedProtocols }
                    if (ok.isNotEmpty()) s.enabledProtocols = ok.toTypedArray()
                } catch (e: Exception) {
                }
            }
            return s
        }
    }

    fun install(ctx: Context) {
        val oldApi = android.os.Build.VERSION.SDK_INT <= 25
        // Chỉ dò giờ khi máy cũ hoặc đồng hồ rõ ràng sai (năm < 2025)
        val skew = if (oldApi || System.currentTimeMillis() < MIN_OK_MS) clockSkewMs() else 0L
        val fixDate = Math.abs(skew) > 12L * 3600_000L
        if (fixDate) info = "SSL: dong ho may lech " + (skew / 3600_000L) + " gio (may: " + Date() + ") -> kiem tra chung chi theo gio chuan"
        else if (System.currentTimeMillis() < MIN_OK_MS) info = "SSL: dong ho may sai (" + Date() + ") nhung khong lay duoc gio chuan"
        if (!oldApi && !fixDate) return
        try {
            val cf = CertificateFactory.getInstance("X.509")
            val ks = KeyStore.getInstance(KeyStore.getDefaultType())
            ks.load(null, null)
            ctx.resources.openRawResource(R.raw.cacerts).use { ins ->
                var i = 0
                for (c in cf.generateCertificates(ins)) ks.setCertificateEntry("ca" + (i++), c)
            }
            val extraF = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            extraF.init(ks)
            val extra = extraF.trustManagers.filterIsInstance<X509TrustManager>().first()
            val defF = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            defF.init(null as KeyStore?)
            val def = defF.trustManagers.filterIsInstance<X509TrustManager>().first()
            val accepted = def.acceptedIssuers + extra.acceptedIssuers
            val tm: X509TrustManager = if (fixDate) {
                DateTm(accepted.map { TrustAnchor(it, null) }.toSet(), skew, accepted)
            } else object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                    def.checkClientTrusted(chain, authType)
                }

                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    try {
                        def.checkServerTrusted(chain, authType)
                    } catch (e: CertificateException) {
                        extra.checkServerTrusted(chain, authType)
                    }
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> = def.acceptedIssuers + extra.acceptedIssuers
            }
            tmRef = tm
            val sc = SSLContext.getInstance("TLS")
            sc.init(null, arrayOf<TrustManager>(tm), null)
            var f: SSLSocketFactory = sc.socketFactory
            if (android.os.Build.VERSION.SDK_INT < 21) f = Tls12Factory(f)   // Android 4.x: bật TLS 1.2
            HttpsURLConnection.setDefaultSSLSocketFactory(f)
        } catch (e: Throwable) {
            // Không cài được thì dùng cấu hình mặc định của máy (ghi lại lý do để chẩn đoán)
            info += " | loi cai SslFix: " + e
        }
    }
}
