// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Bettbox Connections, adapted (user order 2026-12-23).
 * Bettbox reads TrackerInfo from the Clash core every second
 * (lib/views/connection/connections.dart: 1s timer only while
 * the page is foreground, Active/Closed/All tabs, UDP filter;
 * item.dart: icon, network://host:port, relative time,
 * process, up/down speed, chain chip, block button). The
 * Clash core is its own TUN, so it knows every connection.
 *
 * Named adaptation, after the first road failed on device
 * (2026-12-23, Active 0 with traffic flowing): the kernel
 * socket table cannot be enumerated here. Since Android 10
 * /proc/net/{tcp,udp} shows an app only its own sockets, so
 * other apps' TUN sockets never appear, and
 * getConnectionOwnerUid has no tuple to attribute. Zeptun
 * exposes counters only, Xray/AndroidLibXrayLite aggregate
 * outbound stats only, and the access log stays off on
 * purpose (destinations never reach disk).
 *
 * The working road is a memory-only SOCKS5 tap between the
 * TUN bridge (Zeptun or Hev) and the Xray SOCKS inbound: the
 * bridge dials the tap, the tap replays the SOCKS handshake
 * to Xray verbatim and relays bytes both ways, counting per
 * connection. Rows carry destination, open/close and real
 * per-connection rates. History is memory-only, capped,
 * never logged: a connection list is browsing destinations.
 * If the tap cannot bind, the bridge keeps the old direct
 * road to Xray and the page simply stays empty, never a
 * broken tunnel for a list. Named limits: the owning app
 * cannot be known on this road (the bridge's SOCKS client
 * address replaces the app socket), so no package or icon is
 * dressed up; closing one connection stays impossible, so
 * no fake button. Proofs and cleanness dial Xray directly
 * and never appear as rows.
 */
object Connections {
    data class Entry(
        val id: String,
        val network: String,
        val remoteHost: String,
        val remotePort: Int,
        val packageName: String,
        val firstSeenMs: Long,
        val lastSeenMs: Long,
        val closed: Boolean,
        val upRate: Long,
        val downRate: Long,
    )

    private const val TAP_PORT = 11078
    private const val MAX_HISTORY = 200
    private const val UDP_IDLE_CLOSE_MS = 60_000L

    private class Live(
        val id: String,
        val network: String,
        val host: String,
        val port: Int,
        val firstSeenMs: Long,
    ) {
        @Volatile var lastSeenMs: Long = firstSeenMs
        val upBytes = AtomicLong(0)
        val downBytes = AtomicLong(0)
        @Volatile var closed: Boolean = false
        var snapUp: Long = 0
        var snapDown: Long = 0
        var snapMs: Long = firstSeenMs
    }

    private val live = ConcurrentHashMap<String, Live>()
    private val history = ArrayDeque<Entry>()
    private val seq = AtomicLong(0)

    @Volatile
    private var tapStarted = false

    /**
     * The port the TUN bridge should dial: the tap when it is
     * listening, Xray directly when it could not bind. Starts
     * the tap once, process-lifetime; an idle loopback listener
     * is the same exposure class as the Xray inbound beside it.
     */
    @Synchronized
    fun bridgePort(): Int {
        if (!tapStarted) {
            tapStarted = runCatching {
                val server = ServerSocket()
                server.reuseAddress = true
                server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), TAP_PORT))
                Thread({ acceptLoop(server) }, "connections-tap").apply {
                    isDaemon = true
                    start()
                }
                true
            }.getOrDefault(false)
            if (!tapStarted) {
                LivingLog.log("TUN", "connections tap could not bind, bridge dials xray directly")
            }
        }
        return if (tapStarted) TAP_PORT else CoreManager.SOCKS_PORT
    }

    @Synchronized
    fun snapshot(): Pair<List<Entry>, List<Entry>> {
        val now = System.currentTimeMillis()
        val active = ArrayList<Entry>()
        for (entry in live.values) {
            val idleClosed = entry.network == "udp" && now - entry.lastSeenMs > UDP_IDLE_CLOSE_MS
            if (entry.closed || idleClosed) {
                if (live.remove(entry.id, entry)) {
                    history.addFirst(entry.toEntry(now, closed = true))
                    while (history.size > MAX_HISTORY) history.removeLast()
                }
            } else {
                active.add(entry.toEntry(now, closed = false))
            }
        }
        active.sortByDescending { it.firstSeenMs }
        return active to history.toList()
    }

    @Synchronized
    fun clearClosed() = history.clear()

    private fun Live.toEntry(now: Long, closed: Boolean): Entry {
        val up = upBytes.get()
        val down = downBytes.get()
        val dt = (now - snapMs) / 1000.0
        val upRate = if (!closed && dt > 0) ((up - snapUp).coerceAtLeast(0) / dt).toLong() else 0L
        val downRate = if (!closed && dt > 0) ((down - snapDown).coerceAtLeast(0) / dt).toLong() else 0L
        snapUp = up; snapDown = down; snapMs = now
        return Entry(id, network, host, port, "", firstSeenMs, lastSeenMs, closed, upRate, downRate)
    }

    private fun acceptLoop(server: ServerSocket) {
        while (true) {
            val client = runCatching { server.accept() }.getOrNull() ?: return
            Thread({ handle(client) }, "connections-tap-conn").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handle(client: Socket) {
        var upstream: Socket? = null
        var entry: Live? = null
        var udpSocket: DatagramSocket? = null
        try {
            client.tcpNoDelay = true
            val cin = client.getInputStream()
            val cout = client.getOutputStream()
            // Greeting: VER NMETHODS METHODS...
            val head = readFully(cin, 2) ?: return
            if (head[0] != 5.toByte()) return
            val methods = readFully(cin, head[1].toInt() and 0xff) ?: return
            if (methods.none { it == 0.toByte() }) {
                cout.write(byteArrayOf(5, -1)); cout.flush(); return
            }
            cout.write(byteArrayOf(5, 0)); cout.flush()
            // Request: VER CMD RSV ATYP DST.ADDR DST.PORT
            val reqHead = readFully(cin, 4) ?: return
            if (reqHead[0] != 5.toByte()) return
            val cmd = reqHead[1].toInt() and 0xff
            val atyp = reqHead[3].toInt() and 0xff
            val addrBytes = when (atyp) {
                1 -> readFully(cin, 4)
                3 -> {
                    val len = readFully(cin, 1) ?: return
                    val name = readFully(cin, len[0].toInt() and 0xff) ?: return
                    len + name
                }
                4 -> readFully(cin, 16)
                else -> null
            } ?: return
            val portBytes = readFully(cin, 2) ?: return
            val host = hostOf(atyp, addrBytes)
            val port = ((portBytes[0].toInt() and 0xff) shl 8) or (portBytes[1].toInt() and 0xff)
            val request = reqHead + addrBytes + portBytes

            val up = Socket()
            upstream = up
            up.tcpNoDelay = true
            up.connect(InetSocketAddress("127.0.0.1", CoreManager.SOCKS_PORT), 10_000)
            val uin = up.getInputStream()
            val uout = up.getOutputStream()
            uout.write(byteArrayOf(5, 1, 0)); uout.flush()
            val greetReply = readFully(uin, 2) ?: return
            if (greetReply[1] != 0.toByte()) return
            uout.write(request); uout.flush()
            val replyHead = readFully(uin, 4) ?: return
            val replyAtyp = replyHead[3].toInt() and 0xff
            val replyAddr = when (replyAtyp) {
                1 -> readFully(uin, 4)
                3 -> {
                    val len = readFully(uin, 1) ?: return
                    val name = readFully(uin, len[0].toInt() and 0xff) ?: return
                    len + name
                }
                4 -> readFully(uin, 16)
                else -> null
            } ?: return
            val replyPort = readFully(uin, 2) ?: return
            val reply = replyHead + replyAddr + replyPort
            val succeeded = replyHead[1] == 0.toByte()

            if (cmd == 3 && succeeded) {
                // UDP ASSOCIATE: the client sends datagrams to
                // the tap, the tap forwards them to Xray's UDP
                // relay and back, destinations read from the
                // SOCKS UDP header of each datagram.
                val relayHost = hostOf(replyAtyp, replyAddr)
                val relayPort = ((replyPort[0].toInt() and 0xff) shl 8) or
                    (replyPort[1].toInt() and 0xff)
                val udp = DatagramSocket(InetSocketAddress("127.0.0.1", 0))
                udpSocket = udp
                cout.write(
                    byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1,
                        (udp.localPort shr 8).toByte(), udp.localPort.toByte()),
                )
                cout.flush()
                udpRelay(udp, InetSocketAddress(relayHost, relayPort))
                // The association lives while the TCP control
                // connection does; drain it until close.
                val buf = ByteArray(1024)
                while (cin.read(buf) >= 0) { /* discard */ }
                return
            }

            cout.write(reply); cout.flush()
            if (!succeeded || cmd != 1) return
            val liveEntry = Live(
                "tcp/${seq.incrementAndGet()}", "tcp", host, port, System.currentTimeMillis(),
            )
            entry = liveEntry
            live[liveEntry.id] = liveEntry
            val downThread = Thread({
                copyCounted(uin, cout, liveEntry.downBytes, liveEntry)
                runCatching { client.shutdownOutput() }
            }, "connections-tap-down").apply { isDaemon = true; start() }
            copyCounted(cin, uout, liveEntry.upBytes, liveEntry)
            runCatching { up.shutdownOutput() }
            downThread.join(30_000)
        } catch (_: Exception) {
            // A relay leg dying closes this connection only;
            // the tunnel and every other row stand.
        } finally {
            entry?.let {
                it.closed = true
                it.lastSeenMs = System.currentTimeMillis()
            }
            runCatching { udpSocket?.close() }
            runCatching { upstream?.close() }
            runCatching { client.close() }
        }
    }

    private fun udpRelay(udp: DatagramSocket, relay: InetSocketAddress) {
        val clientAddr = AtomicReference<InetSocketAddress?>(null)
        Thread({
            val buf = ByteArray(65_535)
            while (!udp.isClosed) {
                val packet = DatagramPacket(buf, buf.size)
                val ok = runCatching { udp.receive(packet) }.isSuccess
                if (!ok) break
                val from = packet.socketAddress as? InetSocketAddress ?: continue
                if (from == relay) {
                    val dest = clientAddr.get() ?: continue
                    val (host, port) = udpDest(buf, packet.length)
                    if (host != null) countUdp(host, port, down = packet.length.toLong())
                    runCatching {
                        udp.send(DatagramPacket(buf, packet.length, dest))
                    }
                } else {
                    clientAddr.set(from)
                    val (host, port) = udpDest(buf, packet.length)
                    if (host != null) countUdp(host, port, up = packet.length.toLong())
                    runCatching {
                        udp.send(DatagramPacket(buf, packet.length, relay))
                    }
                }
            }
        }, "connections-tap-udp").apply { isDaemon = true; start() }
    }

    private fun countUdp(host: String, port: Int, up: Long = 0, down: Long = 0) {
        val id = "udp/$host:$port"
        val now = System.currentTimeMillis()
        val entry = live.computeIfAbsent(id) { Live(id, "udp", host, port, now) }
        entry.lastSeenMs = now
        if (up > 0) entry.upBytes.addAndGet(up)
        if (down > 0) entry.downBytes.addAndGet(down)
    }

    /** SOCKS UDP header: RSV(2) FRAG(1) ATYP DST.ADDR DST.PORT. */
    private fun udpDest(buf: ByteArray, length: Int): Pair<String?, Int> {
        if (length < 4) return null to 0
        val atyp = buf[3].toInt() and 0xff
        var offset = 4
        val host = when (atyp) {
            1 -> {
                if (length < offset + 6) return null to 0
                val ip = InetAddress.getByAddress(buf.copyOfRange(offset, offset + 4)).hostAddress
                offset += 4
                ip
            }
            3 -> {
                val len = buf[offset].toInt() and 0xff
                if (length < offset + 1 + len + 2) return null to 0
                val name = String(buf, offset + 1, len, Charsets.UTF_8)
                offset += 1 + len
                name
            }
            4 -> {
                if (length < offset + 18) return null to 0
                val ip = InetAddress.getByAddress(buf.copyOfRange(offset, offset + 16)).hostAddress
                offset += 16
                ip
            }
            else -> return null to 0
        }
        val port = ((buf[offset].toInt() and 0xff) shl 8) or (buf[offset + 1].toInt() and 0xff)
        return host to port
    }

    private fun hostOf(atyp: Int, addrBytes: ByteArray): String = when (atyp) {
        1, 4 -> runCatching { InetAddress.getByAddress(addrBytes).hostAddress }
            .getOrDefault("?")
        3 -> String(addrBytes, 1, addrBytes.size - 1, Charsets.UTF_8)
        else -> "?"
    }

    private fun copyCounted(
        input: InputStream, output: OutputStream, counter: AtomicLong, entry: Live,
    ) {
        val buf = ByteArray(32_768)
        try {
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                if (read == 0) continue
                output.write(buf, 0, read)
                output.flush()
                counter.addAndGet(read.toLong())
                entry.lastSeenMs = System.currentTimeMillis()
            }
        } catch (_: Exception) {
            // Peer closed; the caller half-closes the other leg.
        }
    }

    private fun readFully(input: InputStream, count: Int): ByteArray? {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(out, offset, count - offset)
            if (read < 0) return null
            offset += read
        }
        return out
    }
}
