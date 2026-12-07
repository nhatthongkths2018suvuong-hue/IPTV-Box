package com.example.iptvbox

import android.content.Context
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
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
        if (android.os.Build.VERSION.SDK_INT > 25) return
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
            val tm = object : X509TrustManager {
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
            val sc = SSLContext.getInstance("TLS")
            sc.init(null, arrayOf<TrustManager>(tm), null)
            var f: SSLSocketFactory = sc.socketFactory
            if (android.os.Build.VERSION.SDK_INT < 21) f = Tls12Factory(f)   // Android 4.x: bật TLS 1.2
            HttpsURLConnection.setDefaultSSLSocketFactory(f)
        } catch (e: Throwable) {
            // Không cài được thì dùng cấu hình mặc định của máy
        }
    }
}
