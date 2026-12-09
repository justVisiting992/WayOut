package app.wayout.engine

import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * A minimal HTTPS GET through a local SOCKS5 proxy. The target is always sent
 * to the proxy as a domain name (SOCKS ATYP 3), so no name is ever resolved by
 * the phone's own DNS on this path: resolution happens inside the tunnel, at
 * the exit. Used for the list fetch through Aether and for the exit proof
 * fetch through the serving core.
 */
object SocksHttp {
    data class Response(val status: Int, val body: String)

    fun get(
        socksPort: Int,
        host: String,
        path: String,
        timeoutMs: Int = 30_000,
        userAgent: String = "WayOut",
        connectTimeoutMs: Int = timeoutMs,
    ): Response {
        val raw = Socket()
        try {
            raw.connect(InetSocketAddress("127.0.0.1", socksPort), connectTimeoutMs)
            raw.soTimeout = timeoutMs
            val out = raw.getOutputStream()
            val input = raw.getInputStream()
            // SOCKS5 greeting: version 5, one method, no authentication.
            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val greeting = readExactly(input, 2)
            if (greeting[0] != 0x05.toByte() || greeting[1] != 0x00.toByte()) {
                throw IllegalStateException("SOCKS greeting refused")
            }
            // CONNECT with a domain target.
            val hostBytes = host.toByteArray(Charsets.UTF_8)
            val request = ByteArrayOutputStream()
            request.write(byteArrayOf(0x05, 0x01, 0x00, 0x03, hostBytes.size.toByte()))
            request.write(hostBytes)
            request.write(byteArrayOf(0x01, 0xBB.toByte())) // port 443
            out.write(request.toByteArray())
            out.flush()
            val head = readExactly(input, 4)
            if (head[1] != 0x00.toByte()) {
                throw IllegalStateException("SOCKS connect failed, code ${head[1]}")
            }
            when (head[3].toInt()) {
                0x01 -> readExactly(input, 4 + 2)
                0x03 -> {
                    val len = readExactly(input, 1)[0].toInt() and 0xFF
                    readExactly(input, len + 2)
                }
                0x04 -> readExactly(input, 16 + 2)
                else -> throw IllegalStateException("SOCKS bad address type")
            }
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(raw, host, 443, true) as SSLSocket
            val params: SSLParameters = ssl.sslParameters
            params.serverNames = listOf(SNIHostName(host))
            ssl.sslParameters = params
            ssl.startHandshake()
            val tlsOut = ssl.getOutputStream()
            val httpRequest =
                "GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: $userAgent\r\nAccept: */*\r\nConnection: close\r\n\r\n"
            tlsOut.write(httpRequest.toByteArray(Charsets.UTF_8))
            tlsOut.flush()
            val responseBytes = ssl.getInputStream().readBytes()
            val text = responseBytes.toString(Charsets.UTF_8)
            val status = text.substringAfter("HTTP/1.1 ", "").substringBefore(" ").toIntOrNull() ?: -1
            val body = text.substringAfter("\r\n\r\n", "")
            return Response(status, decodeChunked(body, text))
        } finally {
            runCatching { raw.close() }
        }
    }

    private fun decodeChunked(body: String, full: String): String {
        if (!full.lowercase().contains("transfer-encoding: chunked")) return body
        val sb = StringBuilder()
        var rest = body
        while (true) {
            val lineEnd = rest.indexOf("\r\n")
            if (lineEnd < 0) break
            val size = rest.substring(0, lineEnd).trim().toIntOrNull(16) ?: break
            if (size <= 0) break
            val start = lineEnd + 2
            if (start + size > rest.length) {
                sb.append(rest.substring(start))
                break
            }
            sb.append(rest.substring(start, start + size))
            rest = rest.substring(start + size + 2)
        }
        return sb.toString()
    }

    private fun readExactly(input: java.io.InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = input.read(buf, read, count - read)
            if (n < 0) throw IllegalStateException("stream closed early")
            read += n
        }
        return buf
    }
}
