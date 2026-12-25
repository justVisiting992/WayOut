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
 * - Every remote leg rides the dedicated DNS test inbound
 *   (CoreManager DNS_TEST_PORT, DnsConfig test rules),
 *   mirroring the serving shape: plain shapes to Aether,
 *   encrypted shapes to the exit, exact preset and
 *   serving destinations first and a narrow standard-port
 *   fallback for a staged custom server. The main inbound
 *   is never the test road: a DoH preset there meets the
 *   encrypted-DNS block and false-fails, a plain leg
 *   there meets the port-53 hijack and proves the serving
 *   resolver, and any leg there can fall into a manual or
 *   preset direct rule and prove a local road instead of
 *   the named server. The caller refuses while not
 *   connected, so a remote test can never dial a resolver
 *   direct beside a dead tunnel, and a non-public remote
 *   literal is refused unsupported here as at parse time.
 *   A bare plain server is tried over SOCKS UDP only, the
 *   road its serving shape rides: a TCP fallback would
 *   prove a road the serving config does not use.
 * - Domestic servers are dialed direct from this app's own
 *   process, which Android keeps outside its own VPN, the
 *   same direct road the domestic-dns rule gives the core.
 *   A domestic hostname with no pinned address reports
 *   unsupported instead of asking the phone resolver for
 *   the resolver and proving that road. System localhost
 *   resolves through the phone resolver, SystemDnsTest.
 *
 * Nothing here logs: the queried name is a fixed public
 * name, results carry only ok, latency and a clamped
 * answer count, and server addresses never leave the
 * caller's UI. quic:// has no test transport here and
 * reports unsupported instead of pretending.
 */
object DnsTest {

    data class Result(val ok: Boolean, val latencyMs: Long, val answers: Int, val unsupported: Boolean = false)

    private const val TEST_NAME = "example.com"
    private const val TIMEOUT_MS = 5_000

    /** Answer counts clamp here: a count is a shape, not a census. */
    internal const val MAX_ANSWERS = 32

    internal fun clampedResult(
        ok: Boolean, latencyMs: Long, answers: Int,
        unsupported: Boolean = false,
    ): Result = Result(
        ok && answers > 0, latencyMs,
        answers.coerceIn(0, MAX_ANSWERS), unsupported,
    )

    /**
     * One deadline for the whole test, every leg: connect,
     * greeting, handshake, head and body share it. A socket
     * timeout alone bounds each read, so a slow-drip peer
     * could hold the test button far past the named budget
     * one byte at a time; every read re-arms from the
     * remaining budget instead.
     */
    private class Deadline(timeoutMs: Long = TIMEOUT_MS.toLong()) {
        private val endNanos = System.nanoTime() + timeoutMs * 1_000_000L

        fun remainingMs(): Int {
            val left = (endNanos - System.nanoTime()) / 1_000_000L
            check(left > 0) { "dns test deadline" }
            return left.toInt().coerceAtLeast(1)
        }

        fun arm(socket: Socket) {
            socket.soTimeout = remainingMs()
        }

        fun arm(socket: DatagramSocket) {
            socket.soTimeout = remainingMs()
        }
    }

    /**
     * The loopback SOCKS port a remote test rides: the
     * dedicated test inbound for every shape, plain and
     * encrypted alike (class doc). Pure, unit tested.
     */
    fun remoteTestSocksPort(server: String): Int =
        CoreManager.DNS_TEST_PORT

    /** Remote leg through the DNS test inbound. Caller gates on connected. */
    fun testRemote(server: String): Result = runCatching {
        val start = System.nanoTime()
        val lower = server.lowercase()
        if (ManualRouting.isNonPublicDnsServer(server)) {
            return Result(false, 0, 0, unsupported = true)
        }
        val socksPort = remoteTestSocksPort(server)
        val answers = when {
            lower.startsWith("https://") ->
                doh(server, viaSocks = true, Deadline(), socksPort)
            lower.startsWith("tcp://") ->
                tcpDns(server.substring(6), viaSocks = true, Deadline(), socksPort)
            lower.startsWith("quic://") ->
                return Result(false, 0, 0, unsupported = true)
            else -> udpViaSocks(server, Deadline(), socksPort)
        }
        clampedResult(answers > 0, elapsedMs(start), answers)
    }.getOrElse { Result(false, 0, 0) }

    /** Domestic leg direct, or the phone resolver for system localhost. */
    fun testDomestic(server: String): Result = runCatching {
        val start = System.nanoTime()
        val deadline = Deadline()
        val lower = server.lowercase()
        val answers = when {
            // Never InetAddress here: its cache can report
            // success on a dead road. The UI routes System
            // through SystemDnsTest no-cache instead.
            server == "localhost" -> return Result(false, 0, 0, unsupported = true)
            lower.startsWith("quic://") -> return Result(false, 0, 0, unsupported = true)
            lower.startsWith("https://") || lower.startsWith("tcp://") -> {
                // A hostname with no pinned address cannot
                // be dialed direct without asking the phone
                // resolver for the resolver: unsupported,
                // never a false no-answer.
                val host = ManualRouting.dnsDestination(server)?.host
                if (host == null ||
                    (literalAddress(host) == null &&
                        host.lowercase() !in PINNED_HOSTS)
                ) {
                    return Result(false, 0, 0, unsupported = true)
                }
                if (lower.startsWith("https://")) {
                    doh(server, viaSocks = false, deadline)
                } else {
                    tcpDns(server.substring(6), viaSocks = false, deadline)
                }
            }
            else -> udpDirect(server, deadline)
        }
        clampedResult(answers > 0, elapsedMs(start), answers)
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

    /**
     * A-record answer count when [bytes] is a matching
     * NOERROR response to the test query, else -1. Pure.
     * The question must echo exactly (name, A, IN), every
     * record in every section must walk inside the packet
     * with nothing trailing, and the answers must belong
     * to the test name: an A record counts only for the
     * test name itself or for the end of its CNAME chain,
     * and only with a public address. An ANCOUNT header
     * alone is a claim any spoofer can make, an A record
     * for some other owner is some other answer, and a
     * private address for a public test name is a
     * rebinding answer, not this resolver proving itself.
     * The count clamps at [MAX_ANSWERS].
     */
    fun parseAnswers(bytes: ByteArray, id: Int): Int {
        if (bytes.size < 12) return -1
        fun u16(at: Int): Int =
            ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
        if (u16(0) != (id and 0xFFFF)) return -1
        val flags = u16(2)
        if (flags and 0x8000 == 0) return -1 // not a response
        if (flags and 0x7800 != 0) return -1 // opcode is not QUERY
        if (flags and 0x0200 != 0) return -1 // truncated: not a proven answer
        if (flags and 0x000F != 0) return -1 // rcode
        if (u16(4) != 1) return -1 // exactly our one question echoed
        val answerCount = u16(6)
        val authorityCount = u16(8)
        val additionalCount = u16(10)
        if (answerCount > 256 || authorityCount > 256 ||
            additionalCount > 256
        ) {
            return -1
        }
        // Walk a possibly compressed name at [at]; returns
        // the offset just past it in the original stream and
        // the decoded name, or null when it leaves the packet
        // or loops.
        fun walkName(at: Int): Pair<Int, String>? {
            var pos = at
            var next = -1
            var jumps = 0
            val labels = ArrayList<String>()
            while (true) {
                if (pos >= bytes.size) return null
                val len = bytes[pos].toInt() and 0xFF
                when {
                    len == 0 -> return (if (next >= 0) next else pos + 1) to
                        labels.joinToString(".")
                    len and 0xC0 == 0xC0 -> {
                        if (pos + 1 >= bytes.size) return null
                        val target = ((len and 0x3F) shl 8) or
                            (bytes[pos + 1].toInt() and 0xFF)
                        if (target >= bytes.size || ++jumps > 8) return null
                        if (next < 0) next = pos + 2
                        pos = target
                    }
                    len and 0xC0 != 0 -> return null
                    else -> {
                        if (pos + 1 + len > bytes.size) return null
                        labels.add(
                            String(bytes, pos + 1, len, Charsets.US_ASCII),
                        )
                        pos += 1 + len
                    }
                }
            }
        }
        val (afterQuestion, questionName) = walkName(12) ?: return -1
        if (!questionName.equals(TEST_NAME, ignoreCase = true)) return -1
        if (afterQuestion + 4 > bytes.size) return -1
        if (u16(afterQuestion) != 1 || u16(afterQuestion + 2) != 1) return -1
        var pos = afterQuestion + 4
        data class Record(
            val owner: String, val type: Int, val rrClass: Int,
            val rdataAt: Int, val rdLength: Int,
        )
        fun walkRecords(count: Int): List<Record>? {
            val records = ArrayList<Record>()
            repeat(count) {
                val (afterName, owner) = walkName(pos) ?: return null
                pos = afterName
                if (pos + 10 > bytes.size) return null
                val type = u16(pos)
                val rrClass = u16(pos + 2)
                val rdLength = u16(pos + 8)
                pos += 10
                if (pos + rdLength > bytes.size) return null
                records.add(
                    Record(
                        owner.lowercase().trimEnd('.'),
                        type, rrClass, pos, rdLength,
                    ),
                )
                pos += rdLength
            }
            return records
        }
        val answers = walkRecords(answerCount) ?: return -1
        walkRecords(authorityCount) ?: return -1
        walkRecords(additionalCount) ?: return -1
        if (pos != bytes.size) return -1 // trailing bytes: not this packet
        // Follow the CNAME chain from the test name. One
        // CNAME per owner, public target names only, no
        // loops, bounded hops.
        var owner = TEST_NAME
        val seen = HashSet<String>()
        while (true) {
            if (!seen.add(owner)) return -1
            val cnames = answers.filter {
                it.owner == owner && it.type == 5 && it.rrClass == 1
            }
            if (cnames.isEmpty()) break
            if (cnames.size > 1) return -1
            val cname = cnames.single()
            val (afterTarget, target) = walkName(cname.rdataAt)
                ?: return -1
            if (afterTarget > cname.rdataAt + cname.rdLength) return -1
            val targetName = target.lowercase().trimEnd('.')
            if (targetName.isEmpty() || '.' !in targetName ||
                ManualRouting.isPrivateDomainScope("domain:$targetName")
            ) {
                return -1
            }
            owner = targetName
            if (seen.size > 8) return -1
        }
        var aRecords = 0
        for (record in answers) {
            if (record.type != 1 || record.rrClass != 1) continue
            if (record.owner != owner) continue
            if (record.rdLength != 4) return -1
            val value = (0 until 4).fold(0L) { acc, i ->
                (acc shl 8) or (bytes[record.rdataAt + i].toLong() and 0xFF)
            }
            if (ManualRouting.isNonPublicV4(value)) return -1
            aRecords++
        }
        return aRecords.coerceAtMost(MAX_ANSWERS)
    }

    private val secureRandom = SecureRandom()
    private fun queryId(): Int = secureRandom.nextInt(0x10000)

    private fun udpDirect(server: String, deadline: Deadline): Int {
        val id = queryId()
        val query = buildQuery(TEST_NAME, id)
        DatagramSocket().use { socket ->
            // Literal only: resolving a name here would leak
            // it to the phone resolver and prove that road.
            val address = literalAddress(server) ?: error("not a literal")
            // Connected UDP: the kernel drops datagrams from
            // any other source, so an off-path spoofer racing
            // the real resolver cannot answer this test. A
            // packet from the right source that is not our
            // response is skipped inside the same deadline.
            socket.connect(address, 53)
            socket.send(DatagramPacket(query, query.size, address, 53))
            val buffer = ByteArray(2048)
            while (true) {
                deadline.arm(socket)
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                val answers = parseAnswers(buffer.copyOf(packet.length), id)
                if (answers >= 0) return answers
            }
        }
    }

    /** SOCKS5 UDP associate to the serving core, query to server:53. */
    private fun udpViaSocks(server: String, deadline: Deadline, socksPort: Int): Int {
        val id = queryId()
        val query = buildQuery(TEST_NAME, id)
        Socket().use { control ->
            control.connect(
                InetSocketAddress("127.0.0.1", socksPort),
                deadline.remainingMs(),
            )
            deadline.arm(control)
            val out = control.getOutputStream()
            val input = control.getInputStream()
            out.write(byteArrayOf(5, 1, 0)); out.flush()
            val greeting = readFully(input, 2, deadline, control)
            check(greeting[0].toInt() == 5 && greeting[1].toInt() == 0) { "socks greeting" }
            // UDP ASSOCIATE, bind 0.0.0.0:0
            out.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0)); out.flush()
            val head = readFully(input, 4, deadline, control)
            check(head[0].toInt() == 5 && head[1].toInt() == 0) { "udp associate refused" }
            val relay = when (head[3].toInt()) {
                1 -> InetAddress.getByAddress(readFully(input, 4, deadline, control))
                4 -> InetAddress.getByAddress(readFully(input, 16, deadline, control))
                3 -> error("domain relay refused")
                else -> error("relay atyp")
            }
            val relayPort = readFully(input, 2, deadline, control).let {
                ((it[0].toInt() and 0xFF) shl 8) or (it[1].toInt() and 0xFF)
            }
            check(relayPort in 1..65535) { "relay port" }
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
                // Only the relay may answer, and only for the
                // exact target and port asked: header and
                // source are both checked, a stray or spoofed
                // datagram is skipped inside the deadline.
                udp.connect(relay, relayPort)
                udp.send(DatagramPacket(packet, packet.size, relay, relayPort))
                val buffer = ByteArray(4096)
                while (true) {
                    deadline.arm(udp)
                    val reply = DatagramPacket(buffer, buffer.size)
                    udp.receive(reply)
                    if (reply.length < 4) continue
                    if (buffer[0].toInt() != 0 || buffer[1].toInt() != 0 ||
                        buffer[2].toInt() != 0
                    ) {
                        continue
                    }
                    var at = 3
                    val replyAddress = when (buffer[at].toInt()) {
                        1 -> {
                            if (reply.length < at + 1 + 4 + 2) continue
                            InetAddress.getByAddress(
                                buffer.copyOfRange(at + 1, at + 5),
                            ).also { at += 1 + 4 }
                        }
                        4 -> {
                            if (reply.length < at + 1 + 16 + 2) continue
                            InetAddress.getByAddress(
                                buffer.copyOfRange(at + 1, at + 17),
                            ).also { at += 1 + 16 }
                        }
                        else -> continue
                    }
                    val replyPort = ((buffer[at].toInt() and 0xFF) shl 8) or
                        (buffer[at + 1].toInt() and 0xFF)
                    at += 2
                    if (replyAddress != target || replyPort != 53) continue
                    if (reply.length <= at) continue
                    val answers = parseAnswers(
                        buffer.copyOfRange(at, reply.length), id,
                    )
                    if (answers >= 0) return answers
                }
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
        "1dot1dot1dot1.cloudflare-dns.com" to "1.1.1.1",
        "cloudflare-dns.com" to "104.16.248.249",
        "dns.quad9.net" to "9.9.9.9",
        "unfiltered.adguard-dns.com" to "94.140.14.140",
        "dns.umbrella.com" to "208.67.220.220",
        "dns.sse.cisco.com" to "208.67.220.220",
        "doh.pub" to "1.12.12.12",
        "dot.pub" to "1.12.12.12",
        "dns.sb" to "45.11.45.11",
    )

    /**
     * A strictly validated IP literal, or null. The address
     * is built from parsed bytes, never handed to
     * InetAddress.getByName as text: getByName on a
     * malformed literal ("a:b", "1:2:3") is a resolver
     * lookup, leaking the string to the phone resolver and
     * proving that road, and its IPv4 reading accepts the
     * old octal spelling ("010.0.0.1") the manual parser
     * refuses, so one spelling would name two servers.
     */
    private fun literalAddress(host: String): InetAddress? {
        val bare = host.removeSurrounding("[", "]")
        if (bare.isEmpty() || '%' in bare) return null
        fun ipv4Bytes(text: String): ByteArray? {
            val parts = text.split('.')
            if (parts.size != 4) return null
            val out = ByteArray(4)
            for ((index, part) in parts.withIndex()) {
                if (part.isEmpty() || part.length > 3 ||
                    !part.all { it.isDigit() }
                ) {
                    return null
                }
                if (part.length > 1 && part.first() == '0') return null
                val value = part.toInt()
                if (value > 255) return null
                out[index] = value.toByte()
            }
            return out
        }
        if (':' !in bare) {
            return ipv4Bytes(bare)?.let { InetAddress.getByAddress(it) }
        }
        var body = bare.lowercase()
        var tail = ByteArray(0)
        if ('.' in body) {
            val lastColon = body.lastIndexOf(':')
            if (lastColon < 0) return null
            tail = ipv4Bytes(body.substring(lastColon + 1)) ?: return null
            body = body.substring(0, lastColon)
            if (body.endsWith(":")) body += ":"
        }
        val halves = body.split("::")
        if (halves.size > 2) return null
        fun side(part: String): List<Int>? {
            if (part.isEmpty()) return emptyList()
            val groups = ArrayList<Int>()
            for (piece in part.split(':')) {
                if (piece.isEmpty() || piece.length > 4 ||
                    !piece.all { it.isDigit() || it in 'a'..'f' }
                ) {
                    return null
                }
                groups.add(piece.toInt(16))
            }
            return groups
        }
        val head = side(halves[0]) ?: return null
        val groups: List<Int> = if (halves.size == 2) {
            val rest = side(halves[1]) ?: return null
            val zeros = 8 - head.size - rest.size - tail.size / 2
            if (zeros < 1) return null
            head + List(zeros) { 0 } + rest
        } else {
            if (head.size + tail.size / 2 != 8) return null
            head
        }
        val bytes = ByteArray(16)
        for ((index, group) in groups.withIndex()) {
            bytes[index * 2] = (group shr 8).toByte()
            bytes[index * 2 + 1] = group.toByte()
        }
        tail.copyInto(bytes, 16 - tail.size)
        return InetAddress.getByAddress(bytes)
    }

    private fun tcpSocket(
        host: String, port: Int, viaSocks: Boolean, deadline: Deadline,
        socksPort: Int = CoreManager.SOCKS_PORT,
    ): Socket {
        check(port in 1..65535) { "port" }
        if (!viaSocks) {
            val address = literalAddress(host)
                ?: PINNED_HOSTS[host.lowercase()]?.let { literalAddress(it) }
                ?: error("unpinned host: refusing phone-resolver lookup")
            return Socket().apply {
                connect(InetSocketAddress(address, port), deadline.remainingMs())
                deadline.arm(this)
            }
        }
        val socket = Socket()
        try {
            socket.connect(
                InetSocketAddress("127.0.0.1", socksPort),
                deadline.remainingMs(),
            )
            deadline.arm(socket)
            val out = socket.getOutputStream()
            val input = socket.getInputStream()
            out.write(byteArrayOf(5, 1, 0)); out.flush()
            val greeting = readFully(input, 2, deadline, socket)
            check(greeting[0].toInt() == 5 && greeting[1].toInt() == 0) {
                "socks greeting"
            }
            val hostBytes = host.toByteArray(Charsets.US_ASCII)
            // Literal check only. getByName on a hostname here
            // resolved it on the phone resolver before the SOCKS
            // dial, leaking the resolver name beside the tunnel.
            val ip = literalAddress(host)
            if (ip == null) {
                // The domain length rides one byte: a longer
                // host would truncate the length and corrupt
                // the request instead of refusing.
                check(hostBytes.size in 1..255) { "host too long" }
                check(host.none { it.isISOControl() || it.isWhitespace() }) {
                    "host shape"
                }
            }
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
            val head = readFully(input, 4, deadline, socket)
            check(head[0].toInt() == 5 && head[1].toInt() == 0) {
                "socks connect refused"
            }
            when (head[3].toInt()) {
                1 -> readFully(input, 4, deadline, socket)
                4 -> readFully(input, 16, deadline, socket)
                3 -> {
                    deadline.arm(socket)
                    val len = input.read()
                    check(len > 0) { "reply domain" }
                    readFully(input, len, deadline, socket)
                }
                else -> error("reply atyp")
            }
            readFully(input, 2, deadline, socket)
            return socket
        } catch (e: Throwable) {
            runCatching { socket.close() }
            throw e
        }
    }

    private fun tcpDns(
        authority: String, viaSocks: Boolean, deadline: Deadline,
        socksPort: Int = CoreManager.SOCKS_PORT,
    ): Int {
        val (host, port) = splitAuthority(authority, 53)
        val id = queryId()
        val query = buildQuery(TEST_NAME, id)
        tcpSocket(host, port, viaSocks, deadline, socksPort).use { socket ->
            val out = socket.getOutputStream()
            out.write(query.size shr 8); out.write(query.size); out.write(query); out.flush()
            val input = socket.getInputStream()
            val length = readFully(input, 2, deadline, socket).let {
                ((it[0].toInt() and 0xFF) shl 8) or (it[1].toInt() and 0xFF)
            }
            check(length in 12..65535) { "dns length" }
            return parseAnswers(readFully(input, length, deadline, socket), id)
        }
    }

    /** DoH GET with dns= parameter, binary body kept binary. */
    private fun doh(
        url: String, viaSocks: Boolean, deadline: Deadline,
        socksPort: Int = CoreManager.SOCKS_PORT,
    ): Int {
        val rest = url.substring(8)
        val slash = rest.indexOf('/')
        val authority = if (slash >= 0) rest.substring(0, slash) else rest
        val path = if (slash >= 0) rest.substring(slash) else "/dns-query"
        // The path and authority ride the request line and
        // Host header verbatim: control characters or spaces
        // in either would be request splitting, so the shape
        // is refused here however the caller staged it.
        check(path.all { !it.isISOControl() && !it.isWhitespace() }) { "doh path" }
        val (host, port) = splitAuthority(authority, 443)
        val id = queryId()
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(buildQuery(TEST_NAME, id))
        val plain = tcpSocket(host, port, viaSocks, deadline, socksPort)
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val ssl = factory.createSocket(plain, host, port, true) as SSLSocket
        ssl.use { socket ->
            deadline.arm(socket)
            socket.sslParameters = SSLParameters().apply {
                if (literalAddress(host) == null) {
                    serverNames = listOf(SNIHostName(host))
                }
                endpointIdentificationAlgorithm = "HTTPS"
            }
            socket.startHandshake()
            val separator = if ('?' in path) "&" else "?"
            val request = "GET $path${separator}dns=$encoded HTTP/1.1\r\n" +
                "Host: $authority\r\nAccept: application/dns-message\r\n" +
                "Connection: close\r\n\r\n"
            socket.getOutputStream().apply {
                write(request.toByteArray(Charsets.US_ASCII)); flush()
            }
            val input = socket.getInputStream()
            val head = readHead(input, deadline, socket)
            check(
                head.startsWith("HTTP/1.1 200") || head.startsWith("HTTP/1.0 200"),
            ) { "doh status" }
            val body = readBody(input, head, deadline, socket)
            return parseAnswers(body, id)
        }
    }

    private fun splitAuthority(authority: String, defaultPort: Int): Pair<String, Int> {
        check(authority.isNotEmpty() &&
            authority.none { it.isISOControl() || it.isWhitespace() || it == '@' }
        ) { "authority shape" }
        fun portOf(text: String): Int {
            check(text.isNotEmpty() && text.all { it.isDigit() }) { "port shape" }
            val port = text.toIntOrNull() ?: error("port shape")
            check(port in 1..65535) { "port range" }
            return port
        }
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            check(close > 1) { "bracketed host" }
            val host = authority.substring(1, close)
            val tail = authority.substring(close + 1)
            return host to if (tail.isEmpty()) {
                defaultPort
            } else {
                check(tail.startsWith(":")) { "authority tail" }
                portOf(tail.substring(1))
            }
        }
        val colon = authority.lastIndexOf(':')
        return if (colon > 0 && authority.indexOf(':') == colon) {
            authority.substring(0, colon) to portOf(authority.substring(colon + 1))
        } else {
            authority to defaultPort
        }
    }

    private fun readFully(
        input: InputStream, count: Int, deadline: Deadline, socket: Socket,
    ): ByteArray {
        val buffer = ByteArray(count)
        var at = 0
        while (at < count) {
            deadline.arm(socket)
            val read = input.read(buffer, at, count - at)
            check(read > 0) { "eof" }
            at += read
        }
        return buffer
    }

    private fun readHead(input: InputStream, deadline: Deadline, socket: Socket): String {
        val out = ByteArrayOutputStream()
        var matched = 0
        while (out.size() < 64 * 1024) {
            deadline.arm(socket)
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

    private fun readBody(
        input: InputStream, head: String, deadline: Deadline, socket: Socket,
    ): ByteArray {
        val headers = head.lowercase()
        if ("transfer-encoding: chunked" in headers) {
            val out = ByteArrayOutputStream()
            while (true) {
                var line = ""
                while (!line.endsWith("\r\n")) {
                    deadline.arm(socket)
                    val byte = input.read(); check(byte >= 0) { "eof chunk" }
                    line += byte.toChar()
                    check(line.length < 64) { "chunk line" }
                }
                val size = line.trim().substringBefore(';').toIntOrNull(16)
                    ?: error("chunk size")
                check(size in 0..64 * 1024) { "chunk size" }
                if (size == 0) break
                out.write(readFully(input, size, deadline, socket))
                readFully(input, 2, deadline, socket)
                check(out.size() < 64 * 1024) { "body too large" }
            }
            return out.toByteArray()
        }
        val length = Regex("content-length:\\s*(\\d+)").find(headers)
            ?.groupValues?.get(1)?.toIntOrNull()
        return if (length != null) {
            check(length in 12..64 * 1024) { "body length" }
            readFully(input, length, deadline, socket)
        } else {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                deadline.arm(socket)
                val read = input.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                check(out.size() < 64 * 1024) { "body too large" }
            }
            out.toByteArray()
        }
    }
}
