// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.TrafficStats
import android.os.Process
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * Bettbox Connections, adapted (user order 2026-12-23).
 * Bettbox reads TrackerInfo from the Clash core every second
 * (lib/views/connection/connections.dart: 1s timer only while
 * the page is foreground, Active/Closed/All tabs, UDP filter;
 * item.dart: icon, network://host:port, relative time,
 * process, up/down speed, chain chip, block button).
 * Named adaptation: Xray exposes no per-connection API in
 * AndroidLibXrayLite, only aggregate outbound stats, and the
 * access log stays off on purpose (destinations never reach
 * disk). The founded Android road is the kernel socket table
 * (/proc/net/{tcp,tcp6,udp,udp6}) filtered to sockets sourced
 * from the TUN addresses, attributed with
 * ConnectivityManager.getConnectionOwnerUid (API 29, the app
 * floor). History is memory-only, capped, never logged: a
 * connection list is browsing destinations. Per-connection
 * byte counters do not exist on this road, so rates are the
 * owning app's TrafficStats aggregate, labeled as app rate in
 * the UI, never dressed as per-connection. Closing one
 * connection is impossible from here (the socket belongs to
 * another app and Xray has no close API), so no fake button.
 */
object Connections {
    data class Entry(
        val id: String,
        val network: String,
        val remoteHost: String,
        val remotePort: Int,
        val uid: Int,
        val packageName: String,
        val firstSeenMs: Long,
        val lastSeenMs: Long,
        val closed: Boolean,
        val appUpRate: Long,
        val appDownRate: Long,
    )

    private const val TUN_V4 = "172.19.0.1"
    private const val MAX_HISTORY = 200
    private val active = LinkedHashMap<String, Entry>()
    private val closed = ArrayDeque<Entry>()
    private val uidBytes = HashMap<Int, Triple<Long, Long, Long>>()

    @Synchronized
    fun snapshot(context: Context): Pair<List<Entry>, List<Entry>> {
        val now = System.currentTimeMillis()
        val seen = HashMap<String, Entry>()
        for ((file, network, v6) in listOf(
            Triple("/proc/net/tcp", "tcp", false),
            Triple("/proc/net/tcp6", "tcp", true),
            Triple("/proc/net/udp", "udp", false),
            Triple("/proc/net/udp6", "udp", true),
        )) {
            val lines = runCatching { File(file).readLines() }.getOrNull() ?: continue
            for (line in lines.drop(1)) {
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size < 4) continue
                val local = parseAddr(parts[1], v6) ?: continue
                val remote = parseAddr(parts[2], v6) ?: continue
                if (!isTunSource(local.first) || remote.second == 0) continue
                // TCP: established only (01). UDP: connected (01) too.
                if (parts[3] != "01") continue
                val id = "$network/${local.first}:${local.second}-${remote.first}:${remote.second}"
                val uid = ownerUid(context, network, local, remote)
                val pkg = packageOf(context, uid)
                val (up, down) = appRates(uid, now)
                val prev = active[id]
                seen[id] = Entry(
                    id, network, remote.first, remote.second, uid, pkg,
                    prev?.firstSeenMs ?: now, now, false, up, down,
                )
            }
        }
        for ((id, entry) in active) {
            if (id !in seen) {
                closed.addFirst(entry.copy(closed = true, appUpRate = 0, appDownRate = 0))
                while (closed.size > MAX_HISTORY) closed.removeLast()
            }
        }
        active.clear(); active.putAll(seen)
        return active.values.sortedByDescending { it.firstSeenMs } to closed.toList()
    }

    @Synchronized
    fun clearClosed() = closed.clear()

    private fun isTunSource(ip: String): Boolean =
        ip == TUN_V4 || ip.startsWith("fc00:0:0:0:172:19:0:") || ip == "fc00::172:19:0:1"

    private fun parseAddr(field: String, v6: Boolean): Pair<String, Int>? {
        val colon = field.lastIndexOf(':')
        if (colon < 0) return null
        val port = field.substring(colon + 1).toIntOrNull(16) ?: return null
        val hex = field.substring(0, colon)
        val bytes = runCatching {
            if (!v6) {
                val v = hex.toLong(16)
                byteArrayOf(
                    (v and 0xff).toByte(), ((v shr 8) and 0xff).toByte(),
                    ((v shr 16) and 0xff).toByte(), ((v shr 24) and 0xff).toByte(),
                )
            } else {
                // /proc/net/tcp6: four 32-bit words, each little-endian.
                val out = ByteArray(16)
                for (w in 0 until 4) {
                    val word = hex.substring(w * 8, w * 8 + 8).toLong(16)
                    for (b in 0 until 4) out[w * 4 + b] = ((word shr (b * 8)) and 0xff).toByte()
                }
                out
            }
        }.getOrNull() ?: return null
        val ip = runCatching { InetAddress.getByAddress(bytes).hostAddress }.getOrNull() ?: return null
        return ip to port
    }

    private fun ownerUid(
        context: Context, network: String,
        local: Pair<String, Int>, remote: Pair<String, Int>,
    ): Int {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return Process.INVALID_UID
        return runCatching {
            cm.getConnectionOwnerUid(
                if (network == "tcp") 6 else 17,
                InetSocketAddress(InetAddress.getByName(local.first), local.second),
                InetSocketAddress(InetAddress.getByName(remote.first), remote.second),
            )
        }.getOrDefault(Process.INVALID_UID)
    }

    private fun packageOf(context: Context, uid: Int): String {
        if (uid < 0) return ""
        return runCatching {
            context.packageManager.getPackagesForUid(uid)?.firstOrNull() ?: ""
        }.getOrDefault("")
    }

    private fun appRates(uid: Int, now: Long): Pair<Long, Long> {
        if (uid < 0) return 0L to 0L
        val rx = TrafficStats.getUidRxBytes(uid)
        val tx = TrafficStats.getUidTxBytes(uid)
        if (rx < 0 || tx < 0) return 0L to 0L
        val prev = uidBytes.put(uid, Triple(tx, rx, now))
        if (prev == null || now <= prev.third) return 0L to 0L
        val dt = (now - prev.third) / 1000.0
        val up = ((tx - prev.first).coerceAtLeast(0) / dt).toLong()
        val down = ((rx - prev.second).coerceAtLeast(0) / dt).toLong()
        return up to down
    }
}
