// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import java.net.InetAddress

/**
 * Pure attribution logic for the Connections tab (user order
 * 2026-12-24: app, destination each app reached, total sent
 * and received per app). Founded road, read in Bettbox and
 * sing-box: the TUN bridge hands the original tuple to Kotlin
 * at flow birth, Kotlin resolves the owner UID with
 * ConnectivityManager.getConnectionOwnerUid, then the package
 * through PackageManager. WayOut's bridges dial the SOCKS tap
 * with destination only, so the bridge flow event and the tap
 * connection are two views of one flow joined here by
 * (protocol, destination) FIFO inside a short window. Named
 * adaptation: Bettbox shows a flat list and no per-app
 * totals; grouping and totals are the user's extension,
 * summed from the tap's own counters. Everything here is
 * memory-only and never logged: destinations and app traffic
 * are browsing history. This file is pure JVM so the
 * correlation, DNS parser, LAN filter and totals are unit
 * tested without a device.
 */
object FlowAttribution {
    /** Unknown owner bucket. Never merged into a real app. */
    const val UNKNOWN_UID = -1

    /**
     * Join window between a bridge flow event and its tap
     * connection. The bridge dials the tap immediately after
     * the flow callback, so seconds are generous; a wider
     * window only raises same-destination swap risk.
     */
    const val JOIN_WINDOW_MS = 5_000L

    /** One bridge flow, UID already resolved at flow birth. */
    data class FlowEvent(
        val protocol: String,
        val destHost: String,
        val destPort: Int,
        val uid: Int,
        val atMs: Long,
    )

    /** One tap connection waiting for its flow event. */
    data class TapClaim(
        val id: String,
        val protocol: String,
        val destHost: String,
        val destPort: Int,
        val atMs: Long,
    )

    /**
     * FIFO correlator, either arrival order. A flow event
     * claims the oldest unmatched tap connection to the same
     * destination inside the window; a tap claim takes the
     * oldest unmatched flow event likewise. Ambiguity is
     * real: two apps dialing one destination concurrently
     * can swap if the bridge dials out of flow order. FIFO
     * plus the tight window is the mitigation; device proof
     * with two apps to one destination decides.
     */
    class Correlator(private val windowMs: Long = JOIN_WINDOW_MS) {
        private val flows = ArrayDeque<FlowEvent>()
        private val claims = ArrayDeque<TapClaim>()

        /** Returns the tap id this flow attributed, or null. */
        @Synchronized
        fun offerFlow(event: FlowEvent, nowMs: Long): String? {
            prune(nowMs)
            val claim = claims.firstOrNull {
                it.protocol == event.protocol &&
                    it.destHost == event.destHost &&
                    it.destPort == event.destPort &&
                    kotlin.math.abs(it.atMs - event.atMs) <= windowMs
            }
            if (claim != null) {
                claims.remove(claim)
                return claim.id
            }
            flows.addLast(event)
            while (flows.size > MAX_PENDING) flows.removeFirst()
            return null
        }

        /** Returns the UID this tap connection attributed, or null. */
        @Synchronized
        fun offerClaim(claim: TapClaim, nowMs: Long): Int? {
            prune(nowMs)
            val event = flows.firstOrNull {
                it.protocol == claim.protocol &&
                    it.destHost == claim.destHost &&
                    it.destPort == claim.destPort &&
                    kotlin.math.abs(it.atMs - claim.atMs) <= windowMs
            }
            if (event != null) {
                flows.remove(event)
                return event.uid
            }
            claims.addLast(claim)
            while (claims.size > MAX_PENDING) claims.removeFirst()
            return null
        }

        @Synchronized
        fun clear() {
            flows.clear()
            claims.clear()
        }

        private fun prune(nowMs: Long) {
            while (flows.isNotEmpty() && nowMs - flows.first().atMs > windowMs) {
                flows.removeFirst()
            }
            while (claims.isNotEmpty() && nowMs - claims.first().atMs > windowMs) {
                claims.removeFirst()
            }
        }

        private companion object {
            const val MAX_PENDING = 512
        }
    }

    /**
     * Per-app totals since connect, kept separate from the
     * capped row history so eviction never subtracts. Closed
     * connections fold in once; live bytes add at snapshot.
     */
    class Totals {
        data class AppTotal(
            val uid: Int,
            val sentBytes: Long,
            val receivedBytes: Long,
        )

        private val closed = HashMap<Int, LongArray>()

        @Synchronized
        fun foldClosed(uid: Int, sentBytes: Long, receivedBytes: Long) {
            val slot = closed.getOrPut(uid) { LongArray(2) }
            slot[0] += sentBytes.coerceAtLeast(0)
            slot[1] += receivedBytes.coerceAtLeast(0)
        }

        @Synchronized
        fun snapshot(live: List<Triple<Int, Long, Long>>): List<AppTotal> {
            val merged = HashMap<Int, LongArray>()
            for ((uid, slot) in closed) merged[uid] = slot.copyOf()
            for ((uid, sent, received) in live) {
                val slot = merged.getOrPut(uid) { LongArray(2) }
                slot[0] += sent.coerceAtLeast(0)
                slot[1] += received.coerceAtLeast(0)
            }
            return merged.map { (uid, slot) -> AppTotal(uid, slot[0], slot[1]) }
        }

        @Synchronized
        fun clear() = closed.clear()
    }

    /**
     * Broadcast, multicast and private LAN destinations.
     * With bypass LAN on these are noise rows (the screenshot
     * showed KDE Connect discovery); with kill switch on
     * they are real tunnel traffic and stay visible. The
     * caller decides; this only classifies.
     */
    fun isLanDestination(host: String): Boolean {
        // IP literals only: getByName on a domain would run a
        // real DNS lookup on the tap road, which must never
        // happen beside live traffic.
        if (host.isEmpty() || host.any { it !in "0123456789abcdefABCDEF.:%[]-" }) {
            return false
        }
        val addr = runCatching {
            InetAddress.getByName(host.trim('[', ']'))
        }.getOrNull() ?: return false
        if (addr.isLoopbackAddress || addr.isMulticastAddress ||
            addr.isLinkLocalAddress || addr.isSiteLocalAddress ||
            addr.isAnyLocalAddress
        ) {
            return true
        }
        val bytes = addr.address
        if (bytes.size == 4) {
            val a = bytes[0].toInt() and 0xff
            val b = bytes[1].toInt() and 0xff
            // 255.255.255.255 broadcast, 100.64.0.0/10 CGNAT is
            // carrier space, not LAN, and stays visible.
            if (a == 255 && b == 255) return true
            if (a == 192 && b == 0) return true // 192.0.0.0/24 special, LAN class
        }
        return false
    }

    /**
     * Plain-DNS answer map at the tap: answer address to
     * queried name with TTL, memory only. FakeDNS pool
     * answers (198.18.0.0/15, 2001:2::/48) then display as
     * the domain the app asked for. Limits: DoH and DoT
     * bypass plain DNS, shared CDN addresses can name the
     * wrong domain, expired TTL falls back to the address.
     * Strict bounds on untrusted bytes: any malformation
     * fails closed to no mapping.
     */
    class DnsNameMap(private val maxEntries: Int = 2_048) {
        private data class Name(val host: String, val expiresMs: Long)

        private val map = LinkedHashMap<String, Name>()

        /** Parses one DNS message; records A/AAAA answers. */
        @Synchronized
        fun observe(message: ByteArray, length: Int, nowMs: Long) {
            val answers = DnsParser.parseAnswers(message, length) ?: return
            for ((address, name, ttlSeconds) in answers) {
                if (ttlSeconds <= 0) continue
                val ttlMs = ttlSeconds.coerceAtMost(MAX_TTL_SECONDS) * 1000L
                map[address] = Name(name, nowMs + ttlMs)
                while (map.size > maxEntries) {
                    map.remove(map.keys.first())
                }
            }
        }

        @Synchronized
        fun lookup(address: String, nowMs: Long): String? {
            val hit = map[address] ?: return null
            if (nowMs > hit.expiresMs) {
                map.remove(address)
                return null
            }
            return hit.host
        }

        @Synchronized
        fun clear() = map.clear()

        private companion object {
            const val MAX_TTL_SECONDS = 3_600L
        }
    }

    /** Minimal strict DNS response parser, answers only. */
    object DnsParser {
        data class Answer(val address: String, val name: String, val ttlSeconds: Long)

        fun parseAnswers(message: ByteArray, length: Int): List<Answer>? {
            if (length < 12 || length > message.size) return null
            val flags = u16(message, 2)
            if (flags and 0x8000 == 0) return null // response only
            val qd = u16(message, 4)
            val an = u16(message, 6)
            if (qd > 8 || an > 64) return null
            var offset = 12
            var questionName: String? = null
            repeat(qd) {
                val (name, next) = readName(message, length, offset) ?: return null
                if (questionName == null) questionName = name
                offset = next + 4 // QTYPE + QCLASS
                if (offset > length) return null
            }
            val name = questionName?.takeIf { it.isNotEmpty() } ?: return null
            val out = ArrayList<Answer>()
            repeat(an) {
                val (_, next) = readName(message, length, offset) ?: return null
                offset = next
                if (offset + 10 > length) return null
                val type = u16(message, offset)
                val ttl = u32(message, offset + 4)
                val rdLength = u16(message, offset + 8)
                offset += 10
                if (offset + rdLength > length) return null
                if ((type == 1 && rdLength == 4) || (type == 28 && rdLength == 16)) {
                    val address = runCatching {
                        InetAddress.getByAddress(
                            message.copyOfRange(offset, offset + rdLength),
                        ).hostAddress
                    }.getOrNull()
                    if (address != null) out.add(Answer(address, name, ttl))
                }
                offset += rdLength
            }
            return out
        }

        /** Reads a possibly compressed name; returns name to next offset. */
        private fun readName(
            message: ByteArray,
            length: Int,
            start: Int,
        ): Pair<String, Int>? {
            val labels = StringBuilder()
            var offset = start
            var nextAfterName = -1
            var jumps = 0
            while (true) {
                if (offset >= length) return null
                val len = message[offset].toInt() and 0xff
                when {
                    len == 0 -> {
                        if (nextAfterName < 0) nextAfterName = offset + 1
                        return labels.toString() to nextAfterName
                    }
                    len and 0xc0 == 0xc0 -> {
                        if (offset + 1 >= length) return null
                        if (nextAfterName < 0) nextAfterName = offset + 2
                        offset = ((len and 0x3f) shl 8) or
                            (message[offset + 1].toInt() and 0xff)
                        if (++jumps > 8) return null
                    }
                    len and 0xc0 != 0 -> return null
                    else -> {
                        if (offset + 1 + len > length || len > 63) return null
                        if (labels.isNotEmpty()) labels.append('.')
                        for (i in 0 until len) {
                            val c = message[offset + 1 + i].toInt() and 0xff
                            // Printable host characters only; a
                            // binary label is not a domain we show.
                            if (c < 0x21 || c > 0x7e) return null
                            labels.append(c.toChar())
                        }
                        if (labels.length > 253) return null
                        offset += 1 + len
                    }
                }
            }
        }

        private fun u16(message: ByteArray, offset: Int): Int =
            ((message[offset].toInt() and 0xff) shl 8) or
                (message[offset + 1].toInt() and 0xff)

        private fun u32(message: ByteArray, offset: Int): Long =
            ((message[offset].toLong() and 0xff) shl 24) or
                ((message[offset + 1].toLong() and 0xff) shl 16) or
                ((message[offset + 2].toLong() and 0xff) shl 8) or
                (message[offset + 3].toLong() and 0xff)
    }
}
