// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * One-shot DNS road test behind the Routing test button.
 *
 * Roads, and why each is leak-safe:
 * - Remote servers are reached only through the serving
 *   core's loopback SOCKS inbound, the same road remote
 *   resolution rides in the serving config. The caller
 *   refuses while not connected, so a remote test can never
 *   dial a resolver direct beside a dead tunnel. Plain and
 *   tcp:// servers on port 53 would meet the core's port-53
 *   hijack there and be answered by the serving config's
 *   resolver, not the named server, so that leg reports
 *   unsupported instead of a false success for a dead or
 *   merely staged server; DoH and non-53 tcp:// legs chain
 *   to the named endpoint itself.
 * - Domestic servers are dialed direct from this app's own
 *   process, which Android keeps outside its own VPN, the
 *   same direct road the domestic-dns rule gives the core.
 *   System localhost resolves through the phone resolver.
 *
 * Nothing here logs: the queried name is a fixed public
 * name, results carry only ok, latency and answer count,
 * and server addresses never leave the caller's UI.
 * quic:// has no test transport here and reports
 * unsupported instead of pretending.
 */
object DnsTest {

    data class Result(val ok: Boolean, val latencyMs: Long, val answers: Int, val unsupported: Boolean = false)

    private const val TEST_NAME = "example.com"
    private const val TIMEOUT_MS = 5_000

    /**
     * Whether a remote test of [server] would be answered by
     * the serving core's port-53 hijack (DnsConfig) instead
     * of the named server: a plain server, whose road here is
     * UDP port 53, and any tcp:// or https:// authority on
     * port 53. Pure, unit tested. Such a test cannot prove
     * the named server, staged or applied, so [testRemote]
     * reports it unsupported, the result shape the UI already
     * words as cannot-test.
     */
    fun remoteRoadIsHijacked(server: String): Boolean {
        val lower = server.lowercase()
        return when {
            lower.startsWith("tcp://") ->
                splitAuthority(server.substring(6).substringBefore('/'), 53)
                    .second == 53
            lower.startsWith("https://") ->
                splitAuthority(
                    server.substring(8).substringBefore('/'), 443,
                ).second == 53
            lower.startsWith("quic://") -> false
            else -> true
        }
    }

    /** Remote leg through the serving SOCKS inbound. Caller gates on connected. */
    fun testRemote(server: String): Result = runCatching {
        if (remoteRoadIsHijacked(server)) {
            return Result(false, 0, 0, unsupported = true)
        }
        val start = System.nanoTime()
        val answers = when {
            server.startsWith("https://") -> doh(server, viaSocks = true)
            server.startsWith("tcp://") -> tcpDns(server.removePrefix("tcp://"), viaSocks = true)
            server.startsWith("quic://") -> return Result(false, 0, 0, unsupported = true)
            else -> udpViaSocks(server)
        }
        Result(answers > 0, elapsedMs(start), answers)
    }.getOrElse { Result(false, 0, 0) }

    /** Domestic leg direct, or the phone resolver for system localhost. */
    fun testDomestic(server: String): Result = runCatching {
        val start = System.nanoTime()
        val answers = when {
            // Never InetAddress here: its cache can report
            // success on a dead road. The UI routes System
            // through SystemDnsTest no-cache instead.
            server == "localhost" -> return Result(false, 0, 0, unsupported = true)
            server.startsWith("https://") -> doh(server, viaSocks = false)
            server.startsWith("tcp://") -> tcpDns(server.removePrefix("tcp://"), viaSocks = false)
            server.startsWith("quic://") -> return Result(false, 0, 0, unsupported = true)
            else -> udpDirect(server)
        }
        Result(answers > 0, elapsedMs(start), answers)
    }.getOrElse { Result(false, 0, 0) }

    private fun elapsedMs(startNanos: Long): Long =
        ((System.nanoTime() - startNanos) / 1_000_000).coerceAtLeast(1)

    /** DNS wire query, A record, recursion desired. Pure, unit tested. */
    fun buildQuery(name: String, id: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(id shr 8); out.write(id)
        out.write(0x01); out.write(0x00) // RD
        out.write(0); out.write(1) // QDCOUNT
        out.write(0); out.write(0)
        out.write(0); out.write(0)
        out.write(0); out.write(0)
        for (label in name.trimEnd('.').split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            require(bytes.isNotEmpty() && bytes.size <= 63) { "bad label" }
            out.write(bytes.size); out.write(bytes)
        }
        out.write(0)
        out.write(0); out.write(1) // A
        out.write(0); out.write(1) // IN
        return out.toByteArray()
    }

    /** Answer count when [bytes] is a matching NOERROR response, else -1. Pure. */
    fun parseAnswers(bytes: ByteArray, id: Int): Int {
        if (bytes.size < 12) return -1
        fun u16(at: Int): Int = ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
        if (u16(0) != (id and 0xFFFF)) return -1
        val flags = u16(2)
        if (flags and 0x8000 == 0) return -1 // not a response
        if (flags and 0x0200 != 0) return -1 // truncated: not a proven answer
        if (flags and 0x000F != 0) return -1 // rcode
        if (u16(4) < 1) return -1 // no question echoed: not our query
        return u16(6) // ANCOUNT
    }

    private val secureRandom = SecureRandom()
    private fun queryId(): Int = secureRandom.nextInt(0x10000)

    private fun udpDirect(server: String): Int {
        val id = queryId()
        val query = buildQuery(TEST_NAME, id)
        DatagramSocket().use { socket ->
            socket.soTimeout = TIMEOUT_MS
            // Literal only: resolving a name here would leak
            // it to the phone resolver and prove that road.
            val address = literalAddress(server) ?: error("not a literal")
            socket.send(DatagramPacket(query, query.size, address, 53))
            val buffer = ByteArray(2048)
            val packet = DatagramPacket(buffer, buffer.size)
            socket.receive(packet)
            return parseAnswers(buffer.copyOf(packet.length), id)
        }
    }

    /** SOCKS5 UDP associate to the serving core, query to server:53. */
    private fun udpViaSocks(server: String): Int {
        val id = queryId()
        val query = buildQuery(TEST_NAME, id)
        Socket().use { control ->
            control.connect(InetSocketAddress("127.0.0.1", CoreManager.SOCKS_PORT), TIMEOUT_MS)
            control.soTimeout = TIMEOUT_MS
            val out = control.getOutputStream()
            val input = control.getInputStream()
            out.write(byteArrayOf(5, 1, 0)); out.flush()
            val greeting = readFully(input, 2)
            check(greeting[0].toInt() == 5 && greeting[1].toInt() == 0) { "socks greeting" }
            // UDP ASSOCIATE, bind 0.0.0.0:0
            out.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0)); out.flush()
            val head = readFully(input, 4)
            check(head[1].toInt() == 0) { "udp associate refused" }
            val relay = when (head[3].toInt()) {
                1 -> InetAddress.getByAddress(readFully(input, 4))
                4 -> InetAddress.getByAddress(readFully(input, 16))
                3 -> error("domain relay refused")
                else -> error("relay atyp")
            }
            val relayPort = readFully(input, 2).let {
                ((it[0].toInt() and 0xFF) shl 8) or (it[1].toInt() and 0xFF)
            }
            val target = literalAddress(server) ?: error("not a literal")
            val packet = ByteArrayOutputStream().apply {
                write(0); write(0); write(0) // RSV, FRAG
                val raw = target.address
                write(if (raw.size == 4) 1 else 4)
                write(raw)
                write(53 shr 8); write(53)
                write(query)
            }.toByteArray()
            DatagramSocket().use { udp ->
                udp.soTimeout = TIMEOUT_MS
                udp.send(DatagramPacket(packet, packet.size, relay, relayPort))
                val buffer = ByteArray(4096)
                val reply = DatagramPacket(buffer, buffer.size)
                udp.receive(reply)
                // Strip SOCKS UDP header: RSV FRAG ATYP addr port.
                var at = 3
                at += when (buffer[at].toInt()) {
                    1 -> 1 + 4
                    4 -> 1 + 16
                    3 -> 1 + 1 + (buffer[at + 1].toInt() and 0xFF)
                    else -> error("reply atyp")
                }
                at += 2
                check(reply.length > at) { "short reply" }
                return parseAnswers(buffer.copyOfRange(at, reply.length), id)
            }
        }
    }

    /** SOCKS5 TCP connect to host:port, or a direct socket when not viaSocks. */
    /** Pinned DoH hosts, mirroring DnsConfig hosts, so a direct test never asks the phone resolver for the resolver. */
    private val PINNED_HOSTS = mapOf(
        "dns.alidns.com" to "223.5.5.5",
        "common.dot.dns.yandex.net" to "77.88.8.8",
        "dns.google" to "8.8.8.8",
        "dns.cloudflare.com" to "162.159.61.8",
        "one.one.one.one" to "1.1.1.1",
        "dns.quad9.net" to "9.9.9.9",
    )

    private fun literalAddress(host: String): InetAddress? {
        val bare = host.removeSurrounding("[", "]")
        val v4 = bare.split('.').takeIf { it.size == 4 }?.all {
            it.isNotEmpty() && it.all(Char::isDigit) && (it.toIntOrNull() ?: 256) in 0..255
        } == true
        val v6 = ':' in bare && bare.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
        if (!v4 && !v6) return null
        return runCatching { InetAddress.getByName(bare) }.getOrNull()
    }

    private fun tcpSocket(host: String, port: Int, viaSocks: Boolean): Socket {
        if (!viaSocks) {
            val address = literalAddress(host)
                ?: PINNED_HOSTS[host.lowercase()]?.let { literalAddress(it) }
                ?: error("unpinned host: refusing phone-resolver lookup")
            return Socket().apply {
                connect(InetSocketAddress(address, port), TIMEOUT_MS)
                soTimeout = TIMEOUT_MS
            }
        }
        val socket = Socket()
        socket.connect(InetSocketAddress("127.0.0.1", CoreManager.SOCKS_PORT), TIMEOUT_MS)
        socket.soTimeout = TIMEOUT_MS
        val out = socket.getOutputStream()
        val input = socket.getInputStream()
        out.write(byteArrayOf(5, 1, 0)); out.flush()
        val greeting = readFully(input, 2)
        check(greeting[0].toInt() == 5 && greeting[1].toInt() == 0) { "socks greeting" }
        val hostBytes = host.toByteArray(Charsets.US_ASCII)
        // Literal check only. getByName on a hostname here
        // resolved it on the phone resolver before the SOCKS
        // dial, leaking the resolver name beside the tunnel.
        val ip = literalAddress(host)
        val request = ByteArrayOutputStream().apply {
            write(5); write(1); write(0)
            if (ip != null) {
                write(if (ip.address.size == 4) 1 else 4); write(ip.address)
            } else {
                // Domain form: resolution happens beyond the
                // SOCKS, never on the phone resolver.
                write(3); write(hostBytes.size); write(hostBytes)
            }
            write(port shr 8); write(port)
        }.toByteArray()
        out.write(request); out.flush()
        val head = readFully(input, 4)
        check(head[1].toInt() == 0) { "socks connect refused" }
        when (head[3].toInt()) {
            1 -> readFully(input, 4)
            4 -> readFully(input, 16)
            3 -> readFully(input, input.read())
            else -> error("reply atyp")
        }
        readFully(input, 2)
        return socket
    }

    private fun tcpDns(authority: String, viaSocks: Boolean): Int {
        val (host, port) = splitAuthority(authority, 53)
        val id = queryId()
        val query = buildQuery(TEST_NAME, id)
        tcpSocket(host, port, viaSocks).use { socket ->
            val out = socket.getOutputStream()
            out.write(query.size shr 8); out.write(query.size); out.write(query); out.flush()
            val input = socket.getInputStream()
            val length = readFully(input, 2).let {
                ((it[0].toInt() and 0xFF) shl 8) or (it[1].toInt() and 0xFF)
            }
            check(length in 12..65535) { "dns length" }
            return parseAnswers(readFully(input, length), id)
        }
    }

    /** DoH GET with dns= parameter, binary body kept binary. */
    private fun doh(url: String, viaSocks: Boolean): Int {
        val rest = url.removePrefix("https://")
        val slash = rest.indexOf('/')
        val authority = if (slash >= 0) rest.substring(0, slash) else rest
        val path = if (slash >= 0) rest.substring(slash) else "/dns-query"
        val (host, port) = splitAuthority(authority, 443)
        val id = queryId()
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(buildQuery(TEST_NAME, id))
        val plain = tcpSocket(host, port, viaSocks)
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val ssl = factory.createSocket(plain, host, port, true) as SSLSocket
        ssl.use { socket ->
            socket.soTimeout = TIMEOUT_MS
            socket.sslParameters = SSLParameters().apply {
                if (literalAddress(host) == null) {
                    serverNames = listOf(SNIHostName(host))
                }
                endpointIdentificationAlgorithm = "HTTPS"
            }
            socket.startHandshake()
            val request = "GET $path?dns=$encoded HTTP/1.1\r\n" +
                "Host: $authority\r\nAccept: application/dns-message\r\n" +
                "Connection: close\r\n\r\n"
            socket.getOutputStream().apply {
                write(request.toByteArray(Charsets.US_ASCII)); flush()
            }
            val input = socket.getInputStream()
            val head = readHead(input)
            check(head.startsWith("HTTP/1.1 200") || head.startsWith("HTTP/1.0 200")) { "doh status" }
            val body = readBody(input, head)
            return parseAnswers(body, id)
        }
    }

    private fun splitAuthority(authority: String, defaultPort: Int): Pair<String, Int> {
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            val host = authority.substring(1, close)
            val tail = authority.substring(close + 1)
            return host to if (tail.startsWith(":")) tail.substring(1).toInt() else defaultPort
        }
        val colon = authority.lastIndexOf(':')
        return if (colon > 0 && authority.indexOf(':') == colon) {
            authority.substring(0, colon) to authority.substring(colon + 1).toInt()
        } else {
            authority to defaultPort
        }
    }

    private fun readFully(input: InputStream, count: Int): ByteArray {
        val buffer = ByteArray(count)
        var at = 0
        while (at < count) {
            val read = input.read(buffer, at, count - at)
            check(read > 0) { "eof" }
            at += read
        }
        return buffer
    }

    private fun readHead(input: InputStream): String {
        val out = ByteArrayOutputStream()
        var matched = 0
        while (out.size() < 64 * 1024) {
            val byte = input.read()
            check(byte >= 0) { "eof in head" }
            out.write(byte)
            matched = when {
                byte == '\r'.code && (matched == 0 || matched == 2) -> matched + 1
                byte == '\n'.code && (matched == 1 || matched == 3) -> matched + 1
                else -> 0
            }
            if (matched == 4) return out.toString(Charsets.US_ASCII.name())
        }
        error("head too large")
    }

    private fun readBody(input: InputStream, head: String): ByteArray {
        val headers = head.lowercase()
        if ("transfer-encoding: chunked" in headers) {
            val out = ByteArrayOutputStream()
            while (true) {
                var line = ""
                while (!line.endsWith("\r\n")) {
                    val byte = input.read(); check(byte >= 0) { "eof chunk" }
                    line += byte.toChar()
                    check(line.length < 64) { "chunk line" }
                }
                val size = line.trim().toInt(16)
                if (size == 0) break
                out.write(readFully(input, size))
                readFully(input, 2)
                check(out.size() < 64 * 1024) { "body too large" }
            }
            return out.toByteArray()
        }
        val length = Regex("content-length:\\s*(\\d+)").find(headers)
            ?.groupValues?.get(1)?.toIntOrNull()
        return if (length != null) {
            check(length in 12..64 * 1024) { "body length" }
            readFully(input, length)
        } else {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                check(out.size() < 64 * 1024) { "body too large" }
            }
            out.toByteArray()
        }
    }
}
