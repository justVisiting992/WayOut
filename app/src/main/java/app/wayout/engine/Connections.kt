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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.Semaphore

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
 * broken tunnel for a list. Closing one connection stays
 * impossible, so no fake button. Proofs and cleanness dial
 * Xray directly and never appear as rows.
 *
 * App attribution (user order 2026-12-24), founded road read
 * in Bettbox and sing-box: the bridge hands the original
 * tuple to Kotlin at flow birth (Zeptun flow callback via
 * the JNI shim, Hev flowCheck on the fallback road), the
 * service resolves the owner UID immediately with
 * getConnectionOwnerUid, and FlowAttribution joins that
 * event to this tap's connection by protocol and destination
 * FIFO in a short window. Per-app totals since connect sum
 * this tap's counters by UID, separate from the capped row
 * history. Plain-DNS answers at the tap recover FakeDNS
 * domains, memory only. Attribution failure is soft: the
 * row lands in the Unknown bucket and traffic never waits
 * on a list. Destinations, domains, apps and totals are
 * never logged and clear on disconnect.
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
        val uid: Int = FlowAttribution.UNKNOWN_UID,
        val displayHost: String = remoteHost,
        val upTotal: Long = 0,
        val downTotal: Long = 0,
    )

    /** One app group: session totals plus live shape. */
    data class AppGroup(
        val uid: Int,
        val packageName: String,
        val activeCount: Int,
        val sentBytes: Long,
        val receivedBytes: Long,
        val upRate: Long,
        val downRate: Long,
        val lastSeenMs: Long,
    )

    data class Snapshot(
        val active: List<Entry>,
        val closed: List<Entry>,
        val groups: List<AppGroup>,
    )

    /**
     * Owner lookup injected by the VPN service, the only
     * caller Android allows: protocol is IPPROTO_TCP or
     * IPPROTO_UDP, addresses are the original TUN tuple.
     * Returns the UID or a negative unknown. Called on the
     * attribution thread at flow birth, never on a bridge
     * callback thread and never on the data path.
     */
    @Volatile
    var uidResolver: ((Int, InetAddress, Int, InetAddress, Int) -> Int)? = null

    /** UID to first package name, injected by the service. */
    @Volatile
    var packageResolver: ((Int) -> String?)? = null

    private const val TAP_PORT = 11078
    private const val MAX_HISTORY = 200
    private const val UDP_IDLE_CLOSE_MS = 60_000L
    private const val HALF_CLOSE_GRACE_MS = 30_000L
    private const val HALF_CLOSE_POLL_MS = 5_000
    // Resource bounds for the tap itself. The bridge is the
    // only intended client; a local process flooding the
    // loopback listener must not mint unbounded threads,
    // sockets or live rows beside live traffic. Relay past
    // the recorded-row cap still flows, unrecorded.
    private const val MAX_TAP_CONNECTIONS = 512
    private const val MAX_LIVE_ROWS = 1_000
    private const val HANDSHAKE_TIMEOUT_MS = 10_000
    private val tapPermits = Semaphore(MAX_TAP_CONNECTIONS)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val activeUdpSockets = ConcurrentHashMap.newKeySet<DatagramSocket>()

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
        @Volatile var uid: Int = FlowAttribution.UNKNOWN_UID
        @Volatile var packageName: String = ""
        var snapUp: Long = 0
        var snapDown: Long = 0
        var snapMs: Long = firstSeenMs
        var lastUpRate: Long = 0
        var lastDownRate: Long = 0
    }

    private val live = ConcurrentHashMap<String, Live>()
    private val history = ArrayDeque<Entry>()
    private val seq = AtomicLong(0)
    private val correlator = FlowAttribution.Correlator()
    private val totals = FlowAttribution.Totals()
    private val dnsNames = FlowAttribution.DnsNameMap()
    private val uidPackages = ConcurrentHashMap<Int, String>()

    @Volatile
    private var bypassLanFilter = false

    @Volatile
    private var sessionActive = false

    /**
     * Attribution work queue: flow callbacks only enqueue,
     * UID resolution runs here immediately after flow birth
     * while the app socket lives. A full queue drops
     * attribution into Unknown; the list never slows traffic.
     */
    private val attributionExecutor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(512),
        { runnable ->
            Thread(runnable, "connections-attribution").apply { isDaemon = true }
        },
        ThreadPoolExecutor.DiscardPolicy(),
    )

    /**
     * Session boundary for totals since connect. Raise may
     * repeat inside one session; totals reset only on the
     * first raise after a disconnect cleared them.
     */
    @Synchronized
    fun beginSession(bypassLan: Boolean) {
        // First raise after a disconnect starts empty even
        // if a late tap or attribution event landed after
        // endSession cleared: nothing from the dead session
        // may ride into this one's rows or totals. A repeat
        // raise inside one session keeps them.
        if (!sessionActive) clearState()
        bypassLanFilter = bypassLan
        sessionActive = true
    }

    /** Disconnect clears every destination, app and total. */
    @Synchronized
    fun endSession() {
        sessionActive = false
        // Blocked encrypted-DNS counts log once, counts
        // only, then clear with the session.
        EncryptedDns.clearCounts()
        clearState()
        // Resolvers capture the service that injected them.
        // Clearing here means a dead session's service is
        // never called again and never retained; the next
        // session injects its own before beginSession.
        uidResolver = null
        packageResolver = null
        // The tap gate closes with the session: relays
        // already standing are cut here instead of riding
        // the teardown window to Xray after disconnect.
        for (socket in activeSockets) runCatching { socket.close() }
        for (socket in activeUdpSockets) runCatching { socket.close() }
    }

    /** Caller holds this object's lock. */
    private fun clearState() {
        live.clear()
        history.clear()
        correlator.clear()
        totals.clear()
        dnsNames.clear()
        uidPackages.clear()
    }

    /**
     * One bridge flow at birth. Enqueue only: the callback
     * threads (Zeptun worker, Hev guard) must not block.
     * Address bytes are raw 4 or 16 byte literals; anything
     * else is ignored into Unknown, never guessed. Hev's
     * encoding is undocumented in the shim, so the strict
     * shape check is the contract until device proof.
     */
    fun onFlow(
        protocol: Int,
        source: ByteArray,
        sourcePort: Int,
        destination: ByteArray,
        destinationPort: Int,
    ) {
        // The tap and bridge callbacks outlive a session;
        // after disconnect nothing may record again until
        // the next beginSession.
        if (!sessionActive) return
        val network = when (protocol) {
            6 -> "tcp"
            17 -> "udp"
            else -> return
        }
        if (source.size != 4 && source.size != 16) return
        if (destination.size != 4 && destination.size != 16) return
        if (sourcePort !in 0..65535 || destinationPort !in 0..65535) return
        val srcBytes = source.copyOf()
        val dstBytes = destination.copyOf()
        val atMs = System.currentTimeMillis()
        runCatching {
            attributionExecutor.execute {
                resolveFlow(network, protocol, srcBytes, sourcePort, dstBytes, destinationPort, atMs)
            }
        }
    }

    private fun resolveFlow(
        network: String,
        protocol: Int,
        source: ByteArray,
        sourcePort: Int,
        destination: ByteArray,
        destinationPort: Int,
        atMs: Long,
    ) {
        if (!sessionActive) return
        val src = runCatching { InetAddress.getByAddress(source) }.getOrNull() ?: return
        val dst = runCatching { InetAddress.getByAddress(destination) }.getOrNull() ?: return
        val destHost = dst.hostAddress ?: return
        if (bypassLanFilter && FlowAttribution.isLanDestination(destHost)) return
        val uid = runCatching {
            uidResolver?.invoke(protocol, src, sourcePort, dst, destinationPort)
        }.getOrNull()?.takeIf { it >= 0 } ?: FlowAttribution.UNKNOWN_UID
        val pkg = if (uid != FlowAttribution.UNKNOWN_UID) {
            runCatching { packageResolver?.invoke(uid) }.getOrNull()
        } else {
            null
        }
        // Rechecked under the session lock: a disconnect
        // that landed during UID resolution cleared every
        // map, and this late flow must not refill them.
        synchronized(this) {
            if (!sessionActive) return
            if (!pkg.isNullOrEmpty()) {
                if (uidPackages.size >= 512 && !uidPackages.containsKey(uid)) {
                    uidPackages.remove(uidPackages.keys.first())
                }
                uidPackages[uid] = pkg.take(256)
            }
            val claimId = correlator.offerFlow(
                FlowAttribution.FlowEvent(network, destHost, destinationPort, uid, atMs),
                System.currentTimeMillis(),
            )
            if (claimId != null) attach(claimId, uid)
        }
    }

    private fun attach(id: String, uid: Int) {
        val entry = live[id] ?: return
        entry.uid = uid
        entry.packageName = uidPackages[uid] ?: ""
    }

    /** Tap side of the join, at connection birth. */
    private fun claim(entry: Live) {
        val uid = correlator.offerClaim(
            FlowAttribution.TapClaim(
                entry.id, entry.network, entry.host, entry.port, entry.firstSeenMs,
            ),
            System.currentTimeMillis(),
        )
        if (uid != null) {
            entry.uid = uid
            entry.packageName = uidPackages[uid] ?: ""
        }
    }

    private fun filtered(host: String): Boolean =
        bypassLanFilter && FlowAttribution.isLanDestination(host)

    /** Caller holds this object's lock. Closed and idle UDP rows fold out before the cap judges. */
    private fun pruneLiveLocked(now: Long) {
        for (entry in live.values) {
            val idleClosed = entry.network == "udp" &&
                now - entry.lastSeenMs > UDP_IDLE_CLOSE_MS
            if ((entry.closed || idleClosed) && live.remove(entry.id, entry)) {
                totals.foldClosed(entry.uid, entry.upBytes.get(), entry.downBytes.get())
                history.addFirst(entry.toEntry(now, closed = true))
                while (history.size > MAX_HISTORY) history.removeLast()
            }
        }
    }

    @Volatile
    private var tapStarted = false

    /**
     * The port the TUN bridge should dial: the tap when it is
     * listening, Xray directly when it could not bind. Starts
     * the tap once, process-lifetime; an idle loopback listener
     * is the same exposure class as the Xray inbound beside it.
     * Named skip: that loopback exposure itself stands, as
     * ordered; the session gate in acceptLoop is what keeps
     * a local process from relaying outside a session.
     */
    @Synchronized
    fun bridgePort(): Int {
        if (!tapStarted) {
            tapStarted = runCatching {
                val server = ServerSocket()
                try {
                    server.reuseAddress = true
                    server.bind(
                        InetSocketAddress(
                            InetAddress.getByName("127.0.0.1"), TAP_PORT,
                        ),
                    )
                    Thread({ acceptLoop(server) }, "connections-tap").apply {
                        isDaemon = true
                        start()
                    }
                } catch (e: Exception) {
                    // A bind that landed with a thread that
                    // did not start leaked the bound socket:
                    // the port stayed occupied, every retry
                    // failed, and the tap was dead for the
                    // process. Close before reporting failure.
                    runCatching { server.close() }
                    throw e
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
        if (!sessionActive) {
            // No session, no rows: a stray live entry from
            // a dead session drops here instead of folding
            // into history and totals after disconnect.
            clearState()
            return emptyList<Entry>() to emptyList()
        }
        val now = System.currentTimeMillis()
        pruneLiveLocked(now)
        val active = live.values.map { it.toEntry(now, closed = false) }
            .toMutableList()
        active.sortByDescending { it.firstSeenMs }
        return active to history.toList()
    }

    @Synchronized
    fun clearClosed() = history.clear()

    /**
     * Active, closed and per-app groups in one snapshot, so
     * rates share one window. Groups sort by session total
     * descending, Unknown last, then recent activity.
     */
    @Synchronized
    fun snapshotAll(): Snapshot {
        val (active, closed) = snapshot()
        val liveTriples = live.values.map {
            Triple(it.uid, it.upBytes.get(), it.downBytes.get())
        }
        val activeByUid = active.groupBy { it.uid }
        val groups = totals.snapshot(liveTriples).map { total ->
            val rows = activeByUid[total.uid].orEmpty()
            AppGroup(
                uid = total.uid,
                packageName = uidPackages[total.uid]
                    ?: rows.firstOrNull { it.packageName.isNotEmpty() }?.packageName
                    ?: closed.firstOrNull {
                        it.uid == total.uid && it.packageName.isNotEmpty()
                    }?.packageName
                    ?: "",
                activeCount = rows.size,
                sentBytes = total.sentBytes,
                receivedBytes = total.receivedBytes,
                upRate = rows.sumOf { it.upRate },
                downRate = rows.sumOf { it.downRate },
                lastSeenMs = rows.maxOfOrNull { it.lastSeenMs } ?: 0L,
            )
        }.sortedWith(
            compareBy<AppGroup> { it.uid == FlowAttribution.UNKNOWN_UID }
                .thenByDescending { it.sentBytes + it.receivedBytes }
                .thenByDescending { it.lastSeenMs },
        )
        return Snapshot(active, closed, groups)
    }

    private fun Live.toEntry(now: Long, closed: Boolean): Entry {
        val up = upBytes.get()
        val down = downBytes.get()
        val dt = (now - snapMs) / 1000.0
        // Rate window floor: an extra snapshot inside half
        // a second (tab arrival beside the tick) reuses the
        // last rates and leaves the window standing, so a
        // short window cannot spike the displayed rate.
        val upRate: Long
        val downRate: Long
        if (closed) {
            upRate = 0L; downRate = 0L
            snapUp = up; snapDown = down; snapMs = now
        } else if (dt < 0.5) {
            upRate = lastUpRate; downRate = lastDownRate
        } else {
            upRate = ((up - snapUp).coerceAtLeast(0) / dt).toLong()
            downRate = ((down - snapDown).coerceAtLeast(0) / dt).toLong()
            lastUpRate = upRate; lastDownRate = downRate
            snapUp = up; snapDown = down; snapMs = now
        }
        return Entry(
            id, network, host, port, packageName, firstSeenMs, lastSeenMs,
            closed, upRate, downRate,
            uid = uid,
            displayHost = dnsNames.lookup(host, now) ?: host,
            upTotal = up,
            downTotal = down,
        )
    }

    private fun acceptLoop(server: ServerSocket) {
        while (true) {
            val client = runCatching { server.accept() }.getOrNull()
            if (client == null) {
                // Accept failure ends the tap honestly: the
                // started flag falls and the server closes,
                // so bridgePort retries the bind instead of
                // handing the bridge a dead port forever.
                tapStarted = false
                runCatching { server.close() }
                LivingLog.log(
                    "TUN",
                    "connections tap accept failed, bridge dials xray directly",
                )
                return
            }
            // Tap gate: the listener stands for the process,
            // the relay does not. With no session standing a
            // local process gets a closed socket, never a
            // SOCKS road into Xray beside or after a session.
            if (!sessionActive || !tapPermits.tryAcquire()) {
                runCatching { client.close() }
                continue
            }
            val started = runCatching {
                Thread({ handle(client) }, "connections-tap-conn").apply {
                    isDaemon = true
                    start()
                }
            }.isSuccess
            if (!started) {
                tapPermits.release()
                runCatching { client.close() }
            }
        }
    }

    private fun handle(client: Socket) {
        var upstream: Socket? = null
        var entry: Live? = null
        var udpSocket: DatagramSocket? = null
        activeSockets.add(client)
        try {
            if (!sessionActive) return
            client.tcpNoDelay = true
            // Handshake bound: a client that never finishes
            // the greeting or request cannot pin this thread
            // and socket for the process life. The relay
            // legs clear it below; long lived flows stand.
            client.soTimeout = HANDSHAKE_TIMEOUT_MS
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
            // Encrypted-DNS attempt count by shape only,
            // before Xray's block rule answers: the tap is
            // the one road that sees the destination, and
            // no destination is stored or logged.
            if (cmd == 1) EncryptedDns.noteAttempt(host, port)
            val request = reqHead + addrBytes + portBytes

            if (!sessionActive) return
            val up = Socket()
            upstream = up
            activeSockets.add(up)
            up.tcpNoDelay = true
            up.soTimeout = HANDSHAKE_TIMEOUT_MS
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
                activeUdpSockets.add(udp)
                client.soTimeout = 0
                up.soTimeout = 0
                cout.write(
                    byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1,
                        (udp.localPort shr 8).toByte(), udp.localPort.toByte()),
                )
                cout.flush()
                udpRelay(udp, InetSocketAddress(relayHost, relayPort)) {
                    // Upstream UDP death ends the association:
                    // closing the control legs unblocks the
                    // drain below instead of blackholing
                    // datagrams under a live-looking control
                    // connection.
                    runCatching { client.close() }
                    runCatching { up.close() }
                }
                // The association lives while the TCP control
                // connection does; drain it until close.
                val buf = ByteArray(1024)
                while (cin.read(buf) >= 0) { /* discard */ }
                return
            }

            cout.write(reply); cout.flush()
            if (!succeeded || cmd != 1) return
            // Relay legs poll on a short socket timeout so a
            // half-close can be judged by progress inside the
            // copy itself, with no watchdog thread per flow.
            // A timeout with both legs standing just re-reads.
            client.soTimeout = HALF_CLOSE_POLL_MS
            up.soTimeout = HALF_CLOSE_POLL_MS
            val liveEntry = Live(
                "tcp/${seq.incrementAndGet()}", "tcp", host, port, System.currentTimeMillis(),
            )
            entry = liveEntry
            // Bypass-LAN noise rows are relayed, never recorded
            // or counted. Kill switch turns the filter off at
            // session begin, so captured LAN stays visible.
            // Recorded only inside a standing session,
            // under the session lock so a disconnect clear
            // cannot interleave and leave this row behind.
            // The relay itself runs either way.
            synchronized(this) {
                if (sessionActive && !filtered(host)) {
                    pruneLiveLocked(System.currentTimeMillis())
                    if (live.size < MAX_LIVE_ROWS) {
                        live[liveEntry.id] = liveEntry
                        claim(liveEntry)
                    }
                }
            }
            val downDone = java.util.concurrent.atomic.AtomicBoolean(false)
            val upDone = java.util.concurrent.atomic.AtomicBoolean(false)
            val downDoneAt = AtomicLong(0)
            val upDoneAt = AtomicLong(0)
            val downThread = Thread({
                copyCounted(
                    uin, cout, liveEntry.downBytes, liveEntry,
                    dnsInspector = if (port == 53) TcpDnsInspector() else null,
                    otherDone = upDone, otherDoneAt = upDoneAt,
                )
                downDoneAt.set(System.currentTimeMillis())
                downDone.set(true)
                runCatching { client.shutdownOutput() }
            }, "connections-tap-down").apply { isDaemon = true; start() }
            copyCounted(
                cin, uout, liveEntry.upBytes, liveEntry,
                otherDone = downDone, otherDoneAt = downDoneAt,
            )
            upDoneAt.set(System.currentTimeMillis())
            upDone.set(true)
            runCatching { up.shutdownOutput() }
            downThread.join()
        } catch (_: Exception) {
            // A relay leg dying closes this connection only;
            // the tunnel and every other row stand.
        } finally {
            entry?.let {
                it.closed = true
                it.lastSeenMs = System.currentTimeMillis()
                // Flush the closed row into history and
                // totals now, not at the next snapshot: a
                // disconnect clear between close and snapshot
                // must not be the only fold this row gets,
                // and live rows must not pile up closed.
                synchronized(this) {
                    if (sessionActive) {
                        pruneLiveLocked(System.currentTimeMillis())
                    }
                }
            }
            udpSocket?.let { activeUdpSockets.remove(it) }
            runCatching { udpSocket?.close() }
            upstream?.let { activeSockets.remove(it) }
            runCatching { upstream?.close() }
            activeSockets.remove(client)
            runCatching { client.close() }
            tapPermits.release()
        }
    }

    private fun udpRelay(
        udp: DatagramSocket,
        relay: InetSocketAddress,
        onUpstreamDeath: () -> Unit,
    ) {
        val clientAddr = AtomicReference<InetSocketAddress?>(null)
        // Judge the relay by resolved address and port, not
        // InetSocketAddress equality: the SOCKS reply may
        // name the relay by domain while datagrams arrive
        // from its address, and equality then misreads
        // every reply as a client datagram.
        val relayAddress = runCatching {
            InetAddress.getByName(relay.hostString)
        }.getOrNull()
        Thread({
            val buf = ByteArray(65_535)
            while (!udp.isClosed) {
                val packet = DatagramPacket(buf, buf.size)
                val ok = runCatching { udp.receive(packet) }.isSuccess
                if (!ok) {
                    // Receive failure on a standing socket is
                    // upstream death (ICMP refusal, relay
                    // gone), not a quiet end: name it to the
                    // association so it closes whole. A socket
                    // closed by teardown is not death.
                    if (!udp.isClosed) onUpstreamDeath()
                    break
                }
                if (!sessionActive) break
                val from = packet.socketAddress as? InetSocketAddress ?: continue
                val fromRelay = from.port == relay.port &&
                    relayAddress != null && from.address == relayAddress
                if (fromRelay) {
                    val dest = clientAddr.get() ?: continue
                    val parsed = udpDest(buf, packet.length)
                    if (parsed != null) {
                        // Plain DNS answers recover FakeDNS
                        // domains. Copy before the buffer is
                        // reused; parse off the relay thread.
                        if (parsed.port == 53) observeDns(buf, parsed.payloadOffset, packet.length)
                        // Payload bytes only: the SOCKS UDP
                        // header is tap framing, not traffic.
                        countUdp(
                            dest, parsed.host, parsed.port,
                            down = (packet.length - parsed.payloadOffset)
                                .coerceAtLeast(0).toLong(),
                        )
                    }
                    runCatching {
                        udp.send(DatagramPacket(buf, packet.length, dest))
                    }
                } else {
                    // First sender owns the association. Any
                    // other local sender is dropped, never
                    // allowed to hijack the reply road or
                    // inject datagrams under this association.
                    val owner = clientAddr.get()
                    if (owner == null) {
                        if (!clientAddr.compareAndSet(null, from)) continue
                    } else if (owner != from) {
                        continue
                    }
                    val parsed = udpDest(buf, packet.length)
                    if (parsed != null) {
                        EncryptedDns.noteAttempt(parsed.host, parsed.port)
                        countUdp(
                            from, parsed.host, parsed.port,
                            up = (packet.length - parsed.payloadOffset)
                                .coerceAtLeast(0).toLong(),
                        )
                    }
                    runCatching {
                        udp.send(DatagramPacket(buf, packet.length, relay))
                    }
                }
            }
        }, "connections-tap-udp").apply { isDaemon = true; start() }
    }

    @Volatile
    private var lastUdpPruneMs = 0L

    private fun countUdp(
        client: InetSocketAddress,
        host: String,
        port: Int,
        up: Long = 0,
        down: Long = 0,
    ) {
        if (!sessionActive || filtered(host)) return
        // Keyed by association client plus destination: the
        // old destination-only key merged every app into one
        // row and made attribution impossible.
        val id = "udp/${client.address.hostAddress}:${client.port}/$host:$port"
        val now = System.currentTimeMillis()
        // Same session lock as the TCP road: a datagram
        // counted after the disconnect clear would
        // resurrect its row and totals.
        synchronized(this) {
            if (!sessionActive) return
            // Throttled prune on the datagram road itself:
            // idle UDP rows fold out even when no snapshot
            // and no new destination arrives to trigger it.
            if (now - lastUdpPruneMs >= 5_000L) {
                lastUdpPruneMs = now
                pruneLiveLocked(now)
            }
            val existing = live[id]
            if (existing == null) {
                pruneLiveLocked(now)
                if (live.size >= MAX_LIVE_ROWS) return
            }
            var created = false
            val entry = live.computeIfAbsent(id) {
                created = true
                Live(id, "udp", host, port, now)
            }
            if (created) claim(entry)
            entry.lastSeenMs = now
            if (up > 0) entry.upBytes.addAndGet(up)
            if (down > 0) entry.downBytes.addAndGet(down)
        }
    }

    private fun observeDns(buf: ByteArray, offset: Int, length: Int) {
        if (!sessionActive || offset < 0 || offset >= length) return
        val message = buf.copyOfRange(offset, length)
        runCatching {
            attributionExecutor.execute {
                synchronized(this) {
                    if (sessionActive) {
                        dnsNames.observe(message, message.size, System.currentTimeMillis())
                    }
                }
            }
        }
    }

    /**
     * TCP DNS is length-prefixed messages. Bounded
     * reassembly on the down leg only; malformation drops
     * the inspector, never the connection.
     */
    private class TcpDnsInspector {
        private var pending = ByteArray(0)

        fun feed(buf: ByteArray, length: Int) {
            if (pending.size + length > 65_537) {
                pending = ByteArray(0)
                return
            }
            pending += buf.copyOf(length)
            while (pending.size >= 2) {
                val messageLength =
                    ((pending[0].toInt() and 0xff) shl 8) or (pending[1].toInt() and 0xff)
                if (messageLength <= 0 || pending.size < 2 + messageLength) break
                val message = pending.copyOfRange(2, 2 + messageLength)
                pending = pending.copyOfRange(2 + messageLength, pending.size)
                if (!sessionActive) continue
                runCatching {
                    attributionExecutor.execute {
                        synchronized(this@Connections) {
                            if (sessionActive) {
                                dnsNames.observe(
                                    message, message.size, System.currentTimeMillis(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private data class UdpDest(val host: String, val port: Int, val payloadOffset: Int)

    /** SOCKS UDP header: RSV(2) FRAG(1) ATYP DST.ADDR DST.PORT. */
    private fun udpDest(buf: ByteArray, length: Int): UdpDest? {
        if (length < 4) return null
        // RSV must be zero and FRAG must be zero: fragmented
        // SOCKS UDP is not relayed here, and a nonzero FRAG
        // datagram counted as a whole flow would lie.
        if (buf[0] != 0.toByte() || buf[1] != 0.toByte() ||
            buf[2] != 0.toByte()
        ) {
            return null
        }
        val atyp = buf[3].toInt() and 0xff
        var offset = 4
        val host = when (atyp) {
            1 -> {
                if (length < offset + 6) return null
                val ip = InetAddress.getByAddress(buf.copyOfRange(offset, offset + 4)).hostAddress
                offset += 4
                ip
            }
            3 -> {
                val len = buf[offset].toInt() and 0xff
                if (len == 0 || length < offset + 1 + len + 2) return null
                val name = String(buf, offset + 1, len, Charsets.UTF_8)
                offset += 1 + len
                name
            }
            4 -> {
                if (length < offset + 18) return null
                val ip = InetAddress.getByAddress(buf.copyOfRange(offset, offset + 16)).hostAddress
                offset += 16
                ip
            }
            else -> return null
        } ?: return null
        val port = ((buf[offset].toInt() and 0xff) shl 8) or (buf[offset + 1].toInt() and 0xff)
        if (port == 0 || host.isEmpty()) return null
        return UdpDest(host, port, offset + 2)
    }

    private fun hostOf(atyp: Int, addrBytes: ByteArray): String = when (atyp) {
        1, 4 -> runCatching { InetAddress.getByAddress(addrBytes).hostAddress }
            .getOrDefault("?")
        3 -> String(addrBytes, 1, addrBytes.size - 1, Charsets.UTF_8)
            .takeIf { name ->
                name.isNotEmpty() && name.none { it.code < 32 || it.code == 127 }
            } ?: "?"
        else -> "?"
    }

    /**
     * Pure half-close verdict, unit-tested: expired when
     * exactly one leg is done and the other leg has made
     * no progress for the grace bound since the later of
     * the done moment and its last progress.
     */
    internal fun halfCloseExpired(
        downDone: Boolean,
        upDone: Boolean,
        downDoneAtMs: Long,
        upDoneAtMs: Long,
        lastDownProgressAtMs: Long,
        lastUpProgressAtMs: Long,
        nowMs: Long,
        graceMs: Long = HALF_CLOSE_GRACE_MS,
    ): Boolean {
        if (downDone == upDone) return false
        val since = if (downDone) {
            maxOf(downDoneAtMs, lastUpProgressAtMs)
        } else {
            maxOf(upDoneAtMs, lastDownProgressAtMs)
        }
        return nowMs - since >= graceMs
    }

    private fun copyCounted(
        input: InputStream,
        output: OutputStream,
        counter: AtomicLong,
        entry: Live,
        dnsInspector: TcpDnsInspector? = null,
        otherDone: java.util.concurrent.atomic.AtomicBoolean? = null,
        otherDoneAt: AtomicLong? = null,
    ) {
        val buf = ByteArray(32_768)
        var lastProgressAt = System.currentTimeMillis()
        try {
            while (true) {
                val read = try {
                    input.read(buf)
                } catch (_: java.net.SocketTimeoutException) {
                    // Poll tick: both legs standing means a
                    // merely idle flow, re-read. One leg done
                    // means this leg stands on progress grace.
                    val now = System.currentTimeMillis()
                    val expired = otherDone?.get() == true &&
                        now - maxOf(
                            otherDoneAt?.get() ?: 0L, lastProgressAt,
                        ) >= HALF_CLOSE_GRACE_MS
                    if (expired) break else continue
                }
                if (read < 0) break
                if (read == 0) continue
                output.write(buf, 0, read)
                output.flush()
                dnsInspector?.let { runCatching { it.feed(buf, read) } }
                counter.addAndGet(read.toLong())
                lastProgressAt = System.currentTimeMillis()
                entry.lastSeenMs = lastProgressAt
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
