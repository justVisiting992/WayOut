package app.wayout.engine

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Minimal HTTPS through a local SOCKS5 proxy. The target is always sent
 * to the proxy as a domain name (SOCKS ATYP 3), so no name is ever resolved by
 * the phone's own DNS on this path: resolution happens inside the tunnel, at
 * the exit. Used for the list fetch through Aether and for the exit proof
 * fetch through the serving core. The download sibling streams a response
 * body straight to a file, for bodies far too large to hold as text (the
 * geo data files), following redirects through the same proxy.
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
        val ssl = openTlsSocket(socksPort, host, 443, timeoutMs, connectTimeoutMs)
        try {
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
            runCatching { ssl.close() }
        }
    }

    /**
     * Downloads [url] through the SOCKS proxy on [socksPort], streaming
     * the body to [dest] without holding it in memory. Redirects are
     * followed with fresh requests through the same proxy (GitHub
     * release downloads answer 302 to the object host). True only when
     * a 200 body arrived whole and left a non-empty file; the caller
     * owns the temp file on failure.
     */
    fun download(socksPort: Int, url: String, dest: File, timeoutMs: Int = 120_000): Boolean {
        var current = url
        var redirects = 0
        while (true) {
            val uri = try {
                URI(current)
            } catch (e: Exception) {
                return false
            }
            val host = uri.host
            if (uri.scheme != "https" || host.isNullOrEmpty()) return false
            val port = if (uri.port == -1) 443 else uri.port
            val target = buildString {
                append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
                uri.rawQuery?.let {
                    append('?')
                    append(it)
                }
            }
            var socket: SSLSocket? = null
            try {
                socket = openTlsSocket(socksPort, host, port, timeoutMs, timeoutMs)
                val out = socket.getOutputStream()
                val hostHeader = if (port == 443) host else "$host:$port"
                val request =
                    "GET $target HTTP/1.1\r\nHost: $hostHeader\r\nUser-Agent: WayOut\r\nAccept: */*\r\nConnection: close\r\n\r\n"
                out.write(request.toByteArray(Charsets.UTF_8))
                out.flush()
                val input = socket.getInputStream()
                val head = readResponseHead(input) ?: return false
                if (head.status in REDIRECT_STATUSES) {
                    val location = head.headers["location"] ?: return false
                    redirects++
                    if (redirects > 5) return false
                    current = uri.resolve(location).toString()
                    continue
                }
                if (head.status != 200) return false
                val complete = dest.outputStream().use { output -> writeBody(input, head.headers, output) }
                return complete && dest.length() > 0
            } catch (e: Exception) {
                return false
            } finally {
                runCatching { socket?.close() }
            }
        }
    }

    private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)

    private data class ResponseHead(val status: Int, val headers: Map<String, String>)

    /** Opens a TLS socket to [host]:[port] through the SOCKS proxy, handshake complete. The caller closes it. */
    private fun openTlsSocket(
        socksPort: Int,
        host: String,
        port: Int,
        timeoutMs: Int,
        connectTimeoutMs: Int,
    ): SSLSocket {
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
            request.write(byteArrayOf((port shr 8).toByte(), port.toByte()))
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
                .createSocket(raw, host, port, true) as SSLSocket
            val params: SSLParameters = ssl.sslParameters
            params.serverNames = listOf(SNIHostName(host))
            ssl.sslParameters = params
            ssl.startHandshake()
            return ssl
        } catch (e: Exception) {
            runCatching { raw.close() }
            throw e
        }
    }

    /** Reads the status line and headers of one HTTP response, leaving the stream at the body's first byte. */
    private fun readResponseHead(input: InputStream): ResponseHead? {
        val statusLine = readLine(input) ?: return null
        val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: return null
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
        }
        return ResponseHead(status, headers)
    }

    /** Streams one response body to [output] per its framing headers. True when the body arrived whole. */
    private fun writeBody(input: InputStream, headers: Map<String, String>, output: OutputStream): Boolean {
        val encoding = headers["transfer-encoding"]?.lowercase().orEmpty()
        if (encoding.contains("chunked")) return writeChunked(input, output)
        val length = headers["content-length"]?.toLongOrNull()
        if (length != null) return copyExactly(input, output, length)
        // No framing: the body runs to the end of the connection.
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return true
            if (n > 0) output.write(buffer, 0, n)
        }
    }

    private fun writeChunked(input: InputStream, output: OutputStream): Boolean {
        while (true) {
            val sizeLine = readLine(input) ?: return false
            val size = sizeLine.trim().substringBefore(';').toIntOrNull(16) ?: return false
            if (size == 0) {
                // Trailer lines run to an empty line.
                while (true) {
                    val trailer = readLine(input) ?: return false
                    if (trailer.isEmpty()) return true
                }
            }
            if (!copyExactly(input, output, size.toLong())) return false
            // The chunk's trailing CRLF, read as one empty line.
            val end = readLine(input) ?: return false
            if (end.isNotEmpty()) return false
        }
    }

    /** Copies exactly [count] bytes. False when the stream ends early. */
    private fun copyExactly(input: InputStream, output: OutputStream, count: Long): Boolean {
        var remaining = count
        val buffer = ByteArray(16 * 1024)
        while (remaining > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (n < 0) return false
            if (n == 0) continue
            output.write(buffer, 0, n)
            remaining -= n
        }
        return true
    }

    /** One CRLF or LF terminated line, without the terminator. Null on a clean end of stream before any byte. */
    private fun readLine(input: InputStream): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (bytes.size() == 0) null else bytes.toString(Charsets.UTF_8.name())
            if (b == '\n'.code) break
            bytes.write(b)
        }
        return bytes.toString(Charsets.UTF_8.name()).trimEnd('\r')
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

    private fun readExactly(input: InputStream, count: Int): ByteArray {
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
