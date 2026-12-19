package com.agentik8.maxcloud.max

import android.content.Context
import com.agentik8.maxcloud.R
import okhttp3.OkHttpClient
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Общий HTTP/WebSocket клиент. Серверы загрузки файлов Max используют сертификаты
 * российского удостоверяющего центра, которого нет в системном хранилище Android,
 * поэтому корневой сертификат (res/raw/rootca.crt) добавляется к системным.
 */
object Http {
    @Volatile
    private var instance: OkHttpClient? = null

    fun get(context: Context): OkHttpClient {
        instance?.let { return it }
        synchronized(this) {
            instance?.let { return it }
            val created = create(context.applicationContext)
            instance = created
            return created
        }
    }

    private fun create(context: Context): OkHttpClient {
        val extraCerts = context.resources.openRawResource(R.raw.rootca).use {
            CertificateFactory.getInstance("X.509").generateCertificates(it)
        }
        val extraStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            extraCerts.forEachIndexed { index, cert -> setCertificateEntry("extra$index", cert) }
        }
        val defaultTm = trustManager(null)
        val extraTm = trustManager(extraStore)

        val combined = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                defaultTm.checkClientTrusted(chain, authType)
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                try {
                    defaultTm.checkServerTrusted(chain, authType)
                } catch (e: CertificateException) {
                    extraTm.checkServerTrusted(chain, authType)
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> =
                defaultTm.acceptedIssuers + extraTm.acceptedIssuers
        }

        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(combined), null)
        }

        return OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, combined)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.MINUTES)
            .writeTimeout(5, TimeUnit.MINUTES)
            .retryOnConnectionFailure(true)
            .build()
    }

    private fun trustManager(store: KeyStore?): X509TrustManager {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(store)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
    }
}
