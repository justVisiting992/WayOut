// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.net.DnsResolver
import android.os.CancellationSignal
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * System-resolver leg of the DNS test button. DnsResolver
 * with no-cache flags, never InetAddress: a cached answer
 * would report success on a dead road. Null network means
 * the phone's current default road, which for this app's
 * own process is outside its own VPN, the domestic road.
 * A and AAAA both ride, one deadline for the pair: a
 * resolver that answers only one family is still a
 * working system road, and a road that answers neither
 * is not. Only public addresses count, the same answer
 * validation the wire test stands: a private address
 * for the fixed public test name is a rebinding answer,
 * not proof. The count clamps like every test leg.
 * Fixed public name only, nothing logged.
 */
object SystemDnsTest {

    fun test(): DnsTest.Result {
        val start = System.nanoTime()
        val latch = CountDownLatch(2)
        // Atomic: the callback threads write and the caller
        // reads after a timeout with no latch edge between
        // them, so a plain var could report a stale count.
        val answers = AtomicInteger(0)
        val executor = Executors.newFixedThreadPool(2)
        val signals = listOf(CancellationSignal(), CancellationSignal())
        return try {
            val types = listOf(DnsResolver.TYPE_A, DnsResolver.TYPE_AAAA)
            for ((index, type) in types.withIndex()) {
                DnsResolver.getInstance().query(
                    null,
                    "example.com",
                    type,
                    DnsResolver.FLAG_NO_CACHE_LOOKUP or
                        DnsResolver.FLAG_NO_CACHE_STORE,
                    executor,
                    signals[index],
                    object : DnsResolver.Callback<List<InetAddress>> {
                        override fun onAnswer(
                            answer: List<InetAddress>, rcode: Int,
                        ) {
                            if (rcode == 0) {
                                val public = answer.count { isPublic(it) }
                                answers.addAndGet(public)
                            }
                            latch.countDown()
                        }

                        override fun onError(
                            error: DnsResolver.DnsException,
                        ) {
                            latch.countDown()
                        }
                    },
                )
            }
            val finished = latch.await(5, TimeUnit.SECONDS)
            if (!finished) {
                signals.forEach { runCatching { it.cancel() } }
            }
            val latency =
                ((System.nanoTime() - start) / 1_000_000).coerceAtLeast(1)
            DnsTest.clampedResult(
                finished && answers.get() > 0,
                latency,
                if (finished) answers.get() else 0,
            )
        } catch (e: Exception) {
            DnsTest.Result(false, 0, 0)
        } finally {
            executor.shutdownNow()
        }
    }

    /** A public address only, judged on its bytes, never its text. */
    private fun isPublic(address: InetAddress): Boolean {
        val bytes = address.address
        return when (bytes.size) {
            4 -> {
                val value = bytes.fold(0L) { acc, byte ->
                    (acc shl 8) or (byte.toLong() and 0xFF)
                }
                !ManualRouting.isNonPublicV4(value)
            }
            16 -> {
                val groups = IntArray(8) { i ->
                    ((bytes[i * 2].toInt() and 0xFF) shl 8) or
                        (bytes[i * 2 + 1].toInt() and 0xFF)
                }
                !ManualRouting.isNonPublicV6(groups)
            }
            else -> false
        }
    }
}
