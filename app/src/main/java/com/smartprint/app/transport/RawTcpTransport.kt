package com.smartprint.app.transport

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Direct TCP Raw Printing Transport (HP JetDirect / AppSocket, typically port 9100).
 */
object RawTcpTransport {

    suspend fun probePort(host: String, port: Int = 9100, timeoutMs: Int = 2500): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), timeoutMs)
                    true
                }
            }.getOrDefault(false)
        }

    suspend fun sendFile(
        host: String,
        port: Int = 9100,
        file: File,
        onProgress: (Float) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val total = file.length().coerceAtLeast(1L)
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 6000)
                socket.soTimeout = 30_000
                socket.tcpNoDelay = true
                val out = socket.getOutputStream()
                var sent = 0L
                file.inputStream().use { input ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        sent += read
                        onProgress((sent.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
                out.flush()
            }
        }
    }
}
