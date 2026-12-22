// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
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
 * the phone's own DNS on this path: resolution happens beyond the
 * local SOCKS, on whichever road the caller chose, the Aether
 * entry or the serving chain. This file cannot prove which road
 * a port belongs to; the caller owns that choice and must never
 * hand it a port that dials direct beside a live tunnel. Used
 * for the list fetch through Aether and for the exit proof
 * fetch through the serving core. Username/password auth (RFC 1929) is
 * supported for a future authenticated internal inbound; it is cleartext
 * on the wire, so it is only ever for the loopback road, never a LAN
 * credential worth protecting. The download sibling streams a response
 * body straight to a file, for bodies far too large to hold as text (the
 * geo data files), following redirects through the same proxy.
 *
 * Contracts: the SOCKS endpoint is always loopback, only the
 * port is the caller's. [get] throws on failure and returns any
 * final status with its body; [download] returns false on any
 * failure and true only for a whole 200 body in a non-empty
 * file, with the caller owning the temp file either way.
 * Redirects stay https, stay on this proxy, and share the one
 * total deadline. Credentials, paths and queries can carry
 * tokens: none of them may be logged by callers, and this
 * file's exception messages never include them. Sections:
 * caps and deadline, [get], [download], SOCKS plus TLS socket
 * opening, then response head and body framing readers.
 */
object SocksHttp {
    data class Response(val status: Int, val body: String)

    // Slice 2, item 8, named adaptations: no proven source
    // fetches through a hand-rolled SOCKS client, so the caps
    // are sized from the bodies this client really carries.
    // Text fetches (trace, list, cleanness page) cap at 16 MiB,
    // far above the list and page; streamed geo downloads cap
    // at 64 MiB, far above the geo files. One header line caps
    // at 64 KiB. timeoutMs is a total deadline for the whole
    // fetch, redirects included, not a per-read timeout: a
    // slow-drip body cannot hold a caller past it.
    private const val MAX_GET_BYTES = 16L * 1024 * 1024
    private const val MAX_DOWNLOAD_BYTES = 64L * 1024 * 1024
    private const val MAX_LINE_BYTES = 64 * 1024
    private const val MAX_HEADER_LINES = 200
    // Total head cap beside the per-line cap: 200 lines at the
    // line cap would otherwise be a 12 MiB header.
    private const val MAX_HEADER_BYTES = 256 * 1024
    private const val MAX_INTERIM_HEADS = 8

    /** Total fetch deadline, monotonic; every read re-arms the socket timeout to what remains. */
    private class Deadline(timeoutMs: Int) {
        private val endNanos = System.nanoTime() + timeoutMs.coerceAtLeast(1) * 1_000_000L

        fun remainingMs(): Long = (endNanos - System.nanoTime()) / 1_000_000L

        fun check() {
            if (remainingMs() <= 0) throw IOException("fetch deadline exceeded")
        }

        fun arm(socket: Socket) {
            val remaining = remainingMs()
            if (remaining <= 0) throw IOException("fetch deadline exceeded")
            socket.soTimeout = remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }

    /**
     * One HTTPS GET through the SOCKS proxy, redirects followed the
     * same way [download] follows them: same status set, same cap,
     * https only, one total deadline across every hop. The body is
     * dechunked as bytes and only then decoded as UTF-8, so a
     * multibyte character split across chunk boundaries survives
     * whole; the old text-first decode measured chunk sizes in
     * characters against a byte count and tore such bodies.
     */
    fun get(
        socksPort: Int,
        host: String,
        path: String,
        timeoutMs: Int = 30_000,
        userAgent: String = "WayOut",
        connectTimeoutMs: Int = timeoutMs,
        socksUsername: String? = null,
        socksPassword: String? = null,
    ): Response {
        require(socksPort in 1..65535) { "bad socks port" }
        require(timeoutMs > 0) { "bad timeout" }
        require(
            host.isNotEmpty() && host.length <= 255 &&
                host.none { it.isWhitespace() || it == '/' || it < ' ' },
        ) { "bad host" }
        require(path.startsWith("/") && path.none { it == '\r' || it == '\n' || it == ' ' }) { "bad path" }
        require(userAgent.none { it == '\r' || it == '\n' }) { "bad user agent" }
        val deadline = Deadline(timeoutMs)
        var currentHost = host
        var currentPort = 443
        var currentPath = path
        var redirects = 0
        while (true) {
            val ssl = openTlsSocket(
                socksPort, currentHost, currentPort, deadline, connectTimeoutMs,
                socksUsername, socksPassword,
            )
            try {
                val tlsOut = ssl.getOutputStream()
                val hostHeader = if (currentPort == 443) currentHost else "$currentHost:$currentPort"
                val httpRequest =
                    "GET $currentPath HTTP/1.1\r\nHost: $hostHeader\r\nUser-Agent: $userAgent\r\nAccept: */*\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n"
                deadline.arm(ssl)
                tlsOut.write(httpRequest.toByteArray(Charsets.UTF_8))
                tlsOut.flush()
                // Buffered once per response: header and chunk
                // lines are read a byte at a time by readLine,
                // and unbuffered that is a TLS record read per
                // byte. The buffer is created after the TLS
                // handshake, so it can never swallow handshake
                // bytes the way a buffer on the raw SOCKS socket
                // would.
                val input = BufferedInputStream(ssl.getInputStream(), 16 * 1024)
                val head = readResponseHead(ssl, input, deadline)
                    ?: throw IOException("empty response")
                if (head.status in REDIRECT_STATUSES) {
                    val location = head.headers["location"]
                        ?: return Response(head.status, "")
                    redirects++
                    if (redirects > MAX_REDIRECTS) throw IOException("too many redirects")
                    val resolved = URI("https://$hostHeader$currentPath").resolve(location)
                    if (resolved.scheme != "https" || resolved.host.isNullOrEmpty()) {
                        throw IOException("redirect left https")
                    }
                    currentHost = resolved.host
                    currentPort = if (resolved.port == -1) 443 else resolved.port
                    if (currentPort !in 1..65535 || currentHost.length > 255) {
                        throw IOException("redirect target out of range")
                    }
                    currentPath = buildString {
                        append(resolved.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
                        resolved.rawQuery?.let {
                            append('?')
                            append(it)
                        }
                    }
                    continue
                }
                val bodyBytes = ByteArrayOutputStream()
                val complete = writeBody(ssl, input, head, bodyBytes, deadline, MAX_GET_BYTES)
                if (!complete) throw IOException("response body incomplete or exceeds size cap")
                return Response(head.status, bodyBytes.toByteArray().toString(Charsets.UTF_8))
            } finally {
                runCatching { ssl.close() }
            }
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
    fun download(
        socksPort: Int, url: String, dest: File, timeoutMs: Int = 120_000,
        socksUsername: String? = null, socksPassword: String? = null,
    ): Boolean {
        if (socksPort !in 1..65535 || timeoutMs <= 0) return false
        val deadline = Deadline(timeoutMs)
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
            if (port !in 1..65535 || host.length > 255) return false
            val target = buildString {
                append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
                uri.rawQuery?.let {
                    append('?')
                    append(it)
                }
            }
            var socket: SSLSocket? = null
            try {
                socket = openTlsSocket(
                    socksPort, host, port, deadline, timeoutMs,
                    socksUsername, socksPassword,
                )
                val out = socket.getOutputStream()
                val hostHeader = if (port == 443) host else "$host:$port"
                val request =
                    "GET $target HTTP/1.1\r\nHost: $hostHeader\r\nUser-Agent: WayOut\r\nAccept: */*\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n"
                deadline.arm(socket)
                out.write(request.toByteArray(Charsets.UTF_8))
                out.flush()
                val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
                val head = readResponseHead(socket, input, deadline) ?: return false
                if (head.status in REDIRECT_STATUSES) {
                    val location = head.headers["location"] ?: return false
                    redirects++
                    if (redirects > MAX_REDIRECTS) return false
                    current = runCatching { uri.resolve(location).toString() }.getOrElse { return false }
                    continue
                }
                if (head.status != 200) return false
                val complete = dest.outputStream().use { output ->
                    writeBody(socket, input, head, output, deadline, MAX_DOWNLOAD_BYTES)
                }
                return complete && dest.length() > 0
            } catch (e: Throwable) {
                // Error included: the socket still closes in the
                // finally below, and a linkage or memory error
                // on this path is a failed download, not a leak.
                return false
            } finally {
                runCatching { socket?.close() }
            }
        }
    }

    private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
    private val FRAMING_HEADERS = setOf(
        "content-length", "transfer-encoding", "content-encoding", "location",
    )
    private const val MAX_REDIRECTS = 5

    private data class ResponseHead(val status: Int, val headers: Map<String, String>)

    /** Opens a TLS socket to [host]:[port] through the SOCKS proxy, handshake complete. The caller closes it. */
    private fun openTlsSocket(
        socksPort: Int,
        host: String,
        port: Int,
        deadline: Deadline,
        connectTimeoutMs: Int,
        socksUsername: String? = null,
        socksPassword: String? = null,
    ): SSLSocket {
        val raw = Socket()
        try {
            val connectMs = minOf(connectTimeoutMs.toLong(), deadline.remainingMs())
            if (connectMs <= 0) throw IOException("fetch deadline exceeded")
            raw.connect(InetSocketAddress("127.0.0.1", socksPort), connectMs.toInt())
            deadline.arm(raw)
            val out = raw.getOutputStream()
            val input = raw.getInputStream()
            // SOCKS5 greeting: no authentication, or username/
            // password when both credentials are given. One
            // credential without the other is a caller error,
            // refused here instead of silently downgrading.
            val useAuth = socksUsername != null || socksPassword != null
            if (useAuth && (socksUsername.isNullOrEmpty() || socksPassword.isNullOrEmpty())) {
                throw IllegalStateException("SOCKS auth needs both username and password")
            }
            out.write(
                if (useAuth) byteArrayOf(0x05, 0x02, 0x00, 0x02)
                else byteArrayOf(0x05, 0x01, 0x00),
            )
            out.flush()
            val greeting = readExactly(raw, input, 2, deadline)
            if (greeting[0] != 0x05.toByte()) {
                throw IllegalStateException("SOCKS greeting refused")
            }
            when (greeting[1].toInt()) {
                0x00 -> {
                    if (useAuth) {
                        // The server chose no-auth although auth
                        // was offered and expected: not the
                        // inbound the caller meant to dial.
                        throw IllegalStateException("SOCKS server refused auth method")
                    }
                }
                0x02 -> {
                    if (!useAuth) throw IllegalStateException("SOCKS greeting refused")
                    val userBytes = socksUsername!!.toByteArray(Charsets.UTF_8)
                    val passBytes = socksPassword!!.toByteArray(Charsets.UTF_8)
                    if (userBytes.size !in 1..255 || passBytes.size !in 1..255) {
                        throw IllegalStateException("SOCKS credential out of shape")
                    }
                    val authRequest = ByteArrayOutputStream()
                    authRequest.write(0x01)
                    authRequest.write(userBytes.size)
                    authRequest.write(userBytes)
                    authRequest.write(passBytes.size)
                    authRequest.write(passBytes)
                    out.write(authRequest.toByteArray())
                    out.flush()
                    val authReply = readExactly(raw, input, 2, deadline)
                    if (authReply[0] != 0x01.toByte() || authReply[1] != 0x00.toByte()) {
                        throw IllegalStateException("SOCKS auth refused")
                    }
                }
                else -> throw IllegalStateException("SOCKS greeting refused")
            }
            // CONNECT with a domain target. The length rides one
            // byte, so an overlong host is refused here instead
            // of wrapping the length byte.
            val hostBytes = host.toByteArray(Charsets.UTF_8)
            if (hostBytes.isEmpty() || hostBytes.size > 255 || port !in 1..65535) {
                throw IllegalStateException("SOCKS target out of range")
            }
            val request = ByteArrayOutputStream()
            request.write(byteArrayOf(0x05, 0x01, 0x00, 0x03, hostBytes.size.toByte()))
            request.write(hostBytes)
            request.write(byteArrayOf((port shr 8).toByte(), port.toByte()))
            out.write(request.toByteArray())
            out.flush()
            val head = readExactly(raw, input, 4, deadline)
            if (head[1] != 0x00.toByte()) {
                throw IllegalStateException("SOCKS connect failed, code ${head[1]}")
            }
            when (head[3].toInt()) {
                0x01 -> readExactly(raw, input, 4 + 2, deadline)
                0x03 -> {
                    val len = readExactly(raw, input, 1, deadline)[0].toInt() and 0xFF
                    readExactly(raw, input, len + 2, deadline)
                }
                0x04 -> readExactly(raw, input, 16 + 2, deadline)
                else -> throw IllegalStateException("SOCKS bad address type")
            }
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(raw, host, port, true) as SSLSocket
            val params: SSLParameters = ssl.sslParameters
            // SNI carries a name, never an IP literal: SNIHostName
            // refuses one, and a redirect may land on an address.
            if (!Cleanness.isValidIpLiteral(host)) {
                params.serverNames = listOf(SNIHostName(host))
            }
            // Hostname verification (slice 2, item 8): SNI alone
            // does not check the certificate names the host.
            // Endpoint identification HTTPS makes the handshake
            // refuse a valid certificate issued for another name.
            params.endpointIdentificationAlgorithm = "HTTPS"
            ssl.sslParameters = params
            deadline.arm(ssl)
            ssl.startHandshake()
            return ssl
        } catch (e: Throwable) {
            // Error included: a linkage error during the SOCKS
            // exchange or the handshake must not leak the raw
            // socket on its way out.
            runCatching { raw.close() }
            throw e
        }
    }

    /**
     * Reads the status line and headers of one HTTP response,
     * leaving the stream at the body's first byte. Interim 1xx
     * heads (100 Continue, 103 Early Hints) are consumed and
     * skipped, bounded: they carry no body and are never the
     * final answer, so returning one would hand the caller an
     * empty success while the real response still sits unread
     * on the wire. 101 Switching Protocols is final here and
     * refused by the body reader: this client asked for no
     * upgrade.
     */
    private fun readResponseHead(socket: Socket, input: InputStream, deadline: Deadline): ResponseHead? {
        var interim = 0
        while (true) {
            val head = readOneHead(socket, input, deadline) ?: return null
            if (head.status !in 100..199 || head.status == 101) return head
            if (++interim > MAX_INTERIM_HEADS) return null
        }
    }

    private fun readOneHead(socket: Socket, input: InputStream, deadline: Deadline): ResponseHead? {
        val statusLine = readLine(socket, input, deadline) ?: return null
        val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
            ?.takeIf { it in 100..599 } ?: return null
        val headers = HashMap<String, String>()
        var lines = 0
        var headBytes = statusLine.length
        while (true) {
            if (++lines > MAX_HEADER_LINES) return null
            val line = readLine(socket, input, deadline) ?: return null
            headBytes += line.length + 2
            if (headBytes > MAX_HEADER_BYTES) return null
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val name = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                // Two different values for a framing or routing
                // header are a disagreement, never a body or a
                // redirect to guess at: content-length,
                // transfer-encoding and content-encoding frame
                // the body, location picks the next road.
                if (name in FRAMING_HEADERS &&
                    headers[name] != null && headers[name] != value
                ) {
                    return null
                }
                headers[name] = value
            }
        }
        return ResponseHead(status, headers)
    }

    /** Streams one response body to [output] per its framing headers, under the deadline and size cap. True when the body arrived whole. */
    private fun writeBody(
        socket: Socket,
        input: InputStream,
        head: ResponseHead,
        output: OutputStream,
        deadline: Deadline,
        capBytes: Long,
    ): Boolean {
        // 204 and 304 carry no body whatever their framing
        // headers claim: a content-length on a 204 names the
        // would-be body of a 200, and reading for it waits for
        // bytes the server will never send. Interim 1xx heads
        // never reach here (readResponseHead skips them); a
        // 101 that does is an upgrade this client never asked
        // for, refused rather than read as an empty success.
        if (head.status == 204 || head.status == 304) return true
        if (head.status in 100..199) return false
        val headers = head.headers
        // Identity is the only content coding this client
        // accepts, and it asks for it by name: a gzip or
        // br body handed to callers as text or written to a
        // geo file would be corrupt data wearing a 200.
        val contentEncoding = headers["content-encoding"]
            ?.split(',')?.map { it.trim().lowercase().substringBefore(';').trim() }
            ?.filter { it.isNotEmpty() }.orEmpty()
        if (contentEncoding.any { it != "identity" }) return false
        // Transfer codings judged as a token list, not a
        // substring: identity alone frames by content-length
        // or connection close, chunked must stand last with
        // only identity before it, and any other coding
        // (gzip, deflate, a chunked that is not last) is a
        // framing this reader cannot honor, refused whole
        // instead of misread.
        val transferEncoding = headers["transfer-encoding"]
            ?.split(',')?.map { it.trim().lowercase().substringBefore(';').trim() }
            ?.filter { it.isNotEmpty() }.orEmpty()
        if (transferEncoding.isNotEmpty()) {
            val chunkedLast = transferEncoding.last() == "chunked" &&
                transferEncoding.dropLast(1).all { it == "identity" }
            val identityOnly = transferEncoding.all { it == "identity" }
            when {
                chunkedLast -> return writeChunked(socket, input, output, deadline, capBytes)
                identityOnly -> Unit
                else -> return false
            }
        }
        val length = headers["content-length"]?.toLongOrNull()
        if (length != null) {
            if (length < 0 || length > capBytes) return false
            return copyExactly(socket, input, output, length, deadline)
        }
        // No framing: the body runs to the end of the connection.
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            deadline.arm(socket)
            val n = input.read(buffer)
            if (n < 0) return true
            if (n > 0) {
                total += n
                if (total > capBytes) return false
                output.write(buffer, 0, n)
            }
        }
    }

    private fun writeChunked(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        deadline: Deadline,
        capBytes: Long,
    ): Boolean {
        var total = 0L
        while (true) {
            val sizeLine = readLine(socket, input, deadline) ?: return false
            val size = sizeLine.trim().substringBefore(';').toIntOrNull(16) ?: return false
            if (size < 0) return false
            if (size == 0) {
                // Trailer lines run to an empty line.
                var trailers = 0
                var trailerBytes = 0
                while (true) {
                    if (++trailers > MAX_HEADER_LINES) return false
                    val trailer = readLine(socket, input, deadline) ?: return false
                    trailerBytes += trailer.length + 2
                    if (trailerBytes > MAX_HEADER_BYTES) return false
                    if (trailer.isEmpty()) return true
                }
            }
            total += size
            if (total > capBytes) return false
            if (!copyExactly(socket, input, output, size.toLong(), deadline)) return false
            // The chunk's trailing CRLF, read as one empty line.
            val end = readLine(socket, input, deadline) ?: return false
            if (end.isNotEmpty()) return false
        }
    }

    /** Copies exactly [count] bytes under the deadline. False when the stream ends early. */
    private fun copyExactly(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        count: Long,
        deadline: Deadline,
    ): Boolean {
        var remaining = count
        val buffer = ByteArray(16 * 1024)
        while (remaining > 0) {
            deadline.arm(socket)
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (n < 0) return false
            if (n == 0) continue
            output.write(buffer, 0, n)
            remaining -= n
        }
        return true
    }

    /** One CRLF or LF terminated line, without the terminator, capped and under the deadline. Null on a clean end of stream before any byte. */
    private fun readLine(socket: Socket, input: InputStream, deadline: Deadline): String? {
        val bytes = ByteArrayOutputStream()
        // The input is buffered by the caller, so most reads
        // never touch the socket. Re-arming the socket timeout
        // per byte was a syscall per byte; arm at the start and
        // every 512 bytes, with a deadline check between, so a
        // slow-drip line still cannot outlive the deadline by
        // more than one socket read.
        deadline.arm(socket)
        var sinceArm = 0
        while (true) {
            val b = input.read()
            if (b < 0) return if (bytes.size() == 0) null else bytes.toString(Charsets.UTF_8.name())
            if (b == '\n'.code) break
            bytes.write(b)
            if (bytes.size() > MAX_LINE_BYTES) throw IOException("header line exceeds size cap")
            if (++sinceArm >= 512) {
                sinceArm = 0
                deadline.arm(socket)
            }
        }
        deadline.check()
        return bytes.toString(Charsets.UTF_8.name()).trimEnd('\r')
    }

    private fun readExactly(socket: Socket, input: InputStream, count: Int, deadline: Deadline): ByteArray {
        val buf = ByteArray(count)
        var read = 0
        while (read < count) {
            deadline.arm(socket)
            val n = input.read(buf, read, count - read)
            if (n < 0) throw IllegalStateException("stream closed early")
            read += n
        }
        return buf
    }
}
