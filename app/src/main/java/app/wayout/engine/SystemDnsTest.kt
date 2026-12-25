// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.net.DnsResolver
import android.os.CancellationSignal
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * System-resolver leg of the DNS test button. DnsResolver
 * with no-cache flags, never InetAddress: a cached answer
 * would report success on a dead road. Null network means
 * the phone's current default road, which for this app's
 * own process is outside its own VPN, the domestic road.
 * Fixed public name only, nothing logged.
 */
object SystemDnsTest {

    fun test(): DnsTest.Result {
        val start = System.nanoTime()
        val latch = CountDownLatch(1)
        // Atomic: the callback thread writes and the caller
        // reads after a timeout with no latch edge between
        // them, so a plain var could report a stale count.
        val answers = java.util.concurrent.atomic.AtomicInteger(0)
        val executor = Executors.newSingleThreadExecutor()
        val signal = CancellationSignal()
        return try {
            DnsResolver.getInstance().query(
                null,
                "example.com",
                DnsResolver.TYPE_A,
                DnsResolver.FLAG_NO_CACHE_LOOKUP or DnsResolver.FLAG_NO_CACHE_STORE,
                executor,
                signal,
                object : DnsResolver.Callback<List<InetAddress>> {
                    override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                        if (rcode == 0) answers.set(answer.size)
                        latch.countDown()
                    }

                    override fun onError(error: DnsResolver.DnsException) {
                        latch.countDown()
                    }
                },
            )
            val finished = latch.await(5, TimeUnit.SECONDS)
            if (!finished) runCatching { signal.cancel() }
            val latency = ((System.nanoTime() - start) / 1_000_000).coerceAtLeast(1)
            DnsTest.Result(finished && answers.get() > 0, latency, if (finished) answers.get() else 0)
        } catch (e: Exception) {
            DnsTest.Result(false, 0, 0)
        } finally {
            executor.shutdownNow()
        }
    }
}
