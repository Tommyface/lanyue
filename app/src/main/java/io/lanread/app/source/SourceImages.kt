package io.lanread.app.source

import android.content.Context
import java.util.concurrent.TimeUnit

/** 图片专用 OkHttp：与 LanApp 的 Coil 加载器同口径（自签证书放行 + HTTP/1.1） */
internal fun sourceImageOkHttp(ctx: Context?): okhttp3.OkHttpClient {
    return okhttp3.OkHttpClient.Builder()
        .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .sslSocketFactory(looseSslFactory().first, looseSslFactory().second)
        .hostnameVerifier { _, _ -> true }
        .build()
}

internal fun looseSslFactory(): Pair<javax.net.ssl.SSLSocketFactory, javax.net.ssl.X509TrustManager> {
    val tm = object : javax.net.ssl.X509TrustManager {
        override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
        override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
        override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
    }
    val ssl = javax.net.ssl.SSLContext.getInstance("SSL")
    ssl.init(null, arrayOf<javax.net.ssl.TrustManager>(tm), java.security.SecureRandom())
    return ssl.socketFactory to tm
}
