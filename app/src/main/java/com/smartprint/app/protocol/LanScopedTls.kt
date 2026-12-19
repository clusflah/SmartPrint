package com.smartprint.app.protocol

import android.annotation.SuppressLint
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Scoped TLS helper for LAN printers/scanners (IPP/eSCL):
 * - Private/LAN hosts (RFC1918, link-local, loopback, .local/.lan) tolerate self-signed printer certificates;
 * - All public internet hosts strictly enforce platform CA chain & hostname verification.
 */
internal object LanScopedTls {

    fun isPrivateOrLanHost(host: String?): Boolean {
        val h = host?.trim()?.lowercase()?.trim('[', ']') ?: return false
        if (h.isEmpty()) return false
        if (h == "localhost" || h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home.arpa")) {
            return true
        }
        val ipv4Parts = h.split('.')
        if (ipv4Parts.size == 4 && ipv4Parts.all { it.toIntOrNull() in 0..255 }) {
            val a = ipv4Parts[0].toInt()
            val b = ipv4Parts[1].toInt()
            return a == 10 ||
                a == 127 ||
                (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 100 && b in 64..127)
        }
        if (h.contains(':')) {
            return h == "::1" || h.startsWith("fe80:") || h.startsWith("fc") || h.startsWith("fd")
        }
        return false
    }

    fun applyTo(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        val systemTm = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        val publicSf = SSLContext.getDefault().socketFactory

        @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
        val lanTm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = systemTm.acceptedIssuers
        }
        val lanSf = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(lanTm), SecureRandom())
        }.socketFactory

        val routingSf = object : SSLSocketFactory() {
            private fun pick(host: String?) = if (isPrivateOrLanHost(host)) lanSf else publicSf
            override fun getDefaultCipherSuites(): Array<String> = publicSf.defaultCipherSuites
            override fun getSupportedCipherSuites(): Array<String> = publicSf.supportedCipherSuites
            override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
                pick(host).createSocket(s, host, port, autoClose)
            override fun createSocket(host: String?, port: Int): Socket = pick(host).createSocket(host, port)
            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
                pick(host).createSocket(host, port, localHost, localPort)
            override fun createSocket(host: InetAddress?, port: Int): Socket =
                pick(host?.hostAddress).createSocket(host, port)
            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
                pick(address?.hostAddress).createSocket(address, port, localAddress, localPort)
        }

        val defaultHv = HttpsURLConnection.getDefaultHostnameVerifier()
        val scopedHv = HostnameVerifier { hostname, session ->
            if (isPrivateOrLanHost(hostname)) true else defaultHv.verify(hostname, session)
        }

        return builder
            .sslSocketFactory(routingSf, systemTm)
            .hostnameVerifier(scopedHv)
    }
}
