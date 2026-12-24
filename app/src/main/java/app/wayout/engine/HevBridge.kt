// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.content.Context
import android.os.Looper
import hev.htproxy.TProxyService
import java.io.File

/**
 * The Hev fallback bridge, ZedSecure's HevTunCore discipline: the config is
 * a YAML file written into filesDir (the JNI takes a path, not a string),
 * start is guarded so a second start never runs, and stop runs on a
 * dedicated thread joined with a timeout (1.5 s on the main thread, 10 s on
 * a worker) because the native stop is not instant. UDP stays in 'udp'
 * mode: the 'tcp' mode is a hev-server extension Xray does not speak.
 *
 * Interrupt discipline (named adaptation): a join interrupted by a
 * caller shutdown never aborts the cleanup it was waiting on. The
 * stop join keeps waiting to its deadline and restores the
 * interrupt flag at the end; a start whose wait for a previous stop
 * is interrupted refuses to start a second bridge beside the one
 * still stopping, and restores the flag so the caller still sees
 * its shutdown.
 *
 * The native start runs on a dedicated worker joined with the
 * same main/worker timeout pair as the stop: a hung native
 * start releases its caller instead of wedging the bridge
 * monitor forever. A start abandoned at the join stops its
 * own bridge when the native call finally returns, and while
 * that worker lives, later starts and stops join it instead
 * of stacking a second native call beside it. The library
 * load is retried through ensureLoaded before every native
 * call until it succeeds, so a missing library is a refusal
 * this attempt, never a poisoned class.
 *
 * State discipline: the running flag is never trusted alone.
 * A flag left true by a native side that died on its own is
 * stale and cleared at the next start instead of refusing
 * every restart; a start that returns false or throws after
 * the native side partly came up is stopped again before the
 * refusal returns, so no half-started bridge leaks; a stop
 * whose native call hangs keeps its worker named in
 * [stopping], and starts and stops join that same worker
 * instead of stacking a second native call beside it. Named
 * limit: a native stop that never returns can never be
 * forced from here, so the bridge stays refused until the
 * process restarts; that refusal is logged every time.
 *
 * Proof contract: [start] returning true means the native start
 * reported success inside its join bound. [stop] returns Unit
 * and proves nothing by returning: a timed-out stop join, or a
 * hung start whose return will stop its own bridge, can leave
 * the native side up after [stop] returns. A caller that needs
 * proof the bridge is down before closing the TUN fd or
 * starting another bridge must ask [isRunning] and treat a
 * still-running or still-stopping bridge as owning the fd.
 * The YAML is interpolated, so its inputs are trusted caller
 * values, not untrusted text: the address check is a character
 * shape guard for the tunnel addresses the service itself
 * assigned, not a full IP validation. Sections: load and
 * running state, [start], [stop], the bounded native workers,
 * join discipline, stats and YAML building.
 */
object HevBridge {
    @Volatile
    private var running = false

    @Volatile
    private var stopping: Thread? = null

    @Volatile
    private var starting: Thread? = null

    // Cached once the library loads, so the isRunning poll
    // does not take the shim's load lock every time. A native
    // call that throws UnsatisfiedLinkError clears it, and the
    // next call retries the load.
    @Volatile
    private var loaded = false

    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        val ok = runCatching { TProxyService.ensureLoaded() }.getOrDefault(false)
        if (ok) loaded = true
        return ok
    }

    fun isRunning(): Boolean = running && nativeRunning()

    @Synchronized
    fun start(
        context: Context, fd: Int, socksPort: Int, mtu: Int, ipv4: String, ipv6: String,
        reason: String = "unspecified",
    ): Boolean {
        val callerFn = LivingLog.callerName(1)
        LivingLog.log(
            "TUN", "hev start requested",
            mapOf(
                "reason" to reason, "callerFn" to callerFn,
                "running" to running.toString(),
                "previousStopping" to (stopping != null).toString(),
                "port" to socksPort.toString(), "mtu" to mtu.toString(),
            ),
        )
        if (fd < 0 || socksPort !in 1..65535 || mtu !in 576..65_535 ||
            !isIpLiteral(ipv4) || !isIpLiteral(ipv6)
        ) {
            LivingLog.log(
                "TUN", "hev start refused, argument out of shape",
                mapOf("reason" to reason, "callerFn" to callerFn),
            )
            return false
        }
        if (!ensureLoaded()) {
            LivingLog.log(
                "TUN", "hev start refused, native library not loaded, will retry next start",
                mapOf(
                    "reason" to reason, "callerFn" to callerFn,
                    "error" to (TProxyService.loadError ?: "unknown"),
                ),
            )
            return false
        }
        starting?.let { previous ->
            val onMain = Looper.myLooper() == Looper.getMainLooper()
            if (!joinUntil(previous, if (onMain) 1_500L else 10_000L)) {
                LivingLog.log(
                    "TUN", "previous hev start still running natively, not starting a second one",
                    mapOf("reason" to reason, "callerFn" to callerFn),
                )
                return false
            }
            if (starting === previous) starting = null
            // The abandoned start stopped its own bridge on
            // return; re-judge from the native state below.
            if (running && nativeRunning()) {
                LivingLog.log("TUN", "hev start refused, already running", mapOf("reason" to reason))
                return false
            }
            running = false
        }
        if (running && nativeRunning()) {
            LivingLog.log("TUN", "hev start refused, already running", mapOf("reason" to reason))
            return false
        }
        if (running) {
            // Stale flag: the native side died on its own and
            // nothing cleared the flag. It must not refuse every
            // later start for the life of the process.
            running = false
            LivingLog.log(
                "TUN", "hev running flag was stale, native side already down, clearing",
                mapOf("reason" to reason, "callerFn" to callerFn),
            )
        }
        if (!running && stopping == null && nativeRunning()) {
            // Native side up with the flag down: a partial start
            // leaked, or another owner started it. Stop it and
            // only start fresh once it is confirmed down.
            LivingLog.log(
                "TUN", "hev native side up with flag down, stopping before start",
                mapOf("reason" to reason, "callerFn" to callerFn),
            )
            if (!stopNativeBounded("hev leaked native side before start: $reason")) {
                return false
            }
        }
        stopping?.let { previous ->
            val onMain = Looper.myLooper() == Looper.getMainLooper()
            val finished = joinUntil(previous, if (onMain) 1_500L else 10_000L)
            if (!finished) {
                LivingLog.log(
                    "TUN", "previous hev still stopping, not starting a second one",
                    mapOf("reason" to reason, "callerFn" to callerFn),
                )
                return false
            }
            stopping = null
        }
        return try {
            val yaml = buildYaml(socksPort, mtu, ipv4, ipv6)
            val file = File(context.filesDir, "hev-tunnel.yaml").apply { writeText(yaml) }
            val ok = startNativeBounded(file.absolutePath, fd, reason, callerFn)
                ?: return false
            running = ok
            if (!ok && nativeRunning()) {
                // Partial start: the native side came up and
                // still reported failure. Stop it before
                // returning the refusal, or it leaks beside
                // whatever bridge the caller falls back to.
                LivingLog.log(
                    "TUN", "hev start reported failure with native side up, stopping it",
                    mapOf("reason" to reason, "callerFn" to callerFn),
                )
                stopNativeBounded("hev partial start cleanup: $reason")
            }
            LivingLog.log(
                "TUN", "hev start",
                mapOf(
                    "ok" to ok.toString(), "port" to socksPort.toString(),
                    "reason" to reason, "callerFn" to callerFn,
                ),
            )
            ok
        } catch (e: Throwable) {
            // Throwable, not Exception: a missing libhev-socks5-tunnel.so
            // surfaces as an UnsatisfiedLinkError from the shim's init.
            LivingLog.log(
                "TUN", "hev start failed",
                mapOf(
                    "error" to (e.message ?: e.javaClass.simpleName),
                    "reason" to reason, "callerFn" to callerFn,
                ),
            )
            running = false
            if (nativeRunning()) {
                LivingLog.log(
                    "TUN", "hev start threw with native side up, stopping it",
                    mapOf("reason" to reason, "callerFn" to callerFn),
                )
                stopNativeBounded("hev partial start cleanup: $reason")
            }
            false
        }
    }

    @Synchronized
    fun stop(reason: String = "unspecified") {
        val callerFn = LivingLog.callerName(1)
        LivingLog.log(
            "TUN", "hev stop requested",
            mapOf(
                "reason" to reason, "callerFn" to callerFn,
                "running" to running.toString(),
                "previousStopping" to (stopping != null).toString(),
            ),
        )
        starting?.let { previous ->
            val onMain = Looper.myLooper() == Looper.getMainLooper()
            if (!joinUntil(previous, if (onMain) 1_500L else 10_000L)) {
                // The abandoned start stops its own bridge when
                // its native call returns; stacking a native
                // stop beside a hung start helps nothing.
                LivingLog.log(
                    "TUN", "hev start still running natively, its return will stop the bridge",
                    mapOf("reason" to reason, "callerFn" to callerFn),
                )
                running = false
                return
            }
            if (starting === previous) starting = null
        }
        if (!running && stopping == null && !nativeRunning()) {
            LivingLog.log("TUN", "hev stop no-op, not running", mapOf("reason" to reason))
            return
        }
        // A previous stop may still be running natively, or a
        // partial start may have left the native side up with
        // the flag down: both meet the same bounded stop here
        // instead of a no-op that leaves the bridge alive.
        running = false
        stopNativeBounded(reason)
    }

    /**
     * One native start on a dedicated worker, joined with the
     * main/worker timeout pair. Null when the join timed out:
     * the worker is kept in [starting], later starts and stops
     * join it instead of stacking, and when the native call
     * finally returns the worker stops its own bridge, so a
     * late start cannot come up beside whatever the caller
     * fell back to. An interrupt during the join is remembered
     * by joinUntil and restored after the deadline, exactly
     * like the stop join.
     */
    private fun startNativeBounded(path: String, fd: Int, reason: String, callerFn: String): Boolean? {
        // ZedSecure's HevTunCore assigns the flow check before every
        // native start; assigning it here, on the start road itself,
        // means a stale check can never survive across starts.
        // WayOut's check (user order 2026-12-24) only observes:
        // it enqueues the original tuple for app attribution in
        // Connections and always allows. Enqueue only, never
        // block, never throw across JNI: the guard is serialized
        // in the accept path of every new flow.
        TProxyService.flowCheck = hev.htproxy.FlowCheck { protocol, source, sourcePort, destination, destinationPort ->
            runCatching {
                Connections.onFlow(protocol, source, sourcePort, destination, destinationPort)
            }
            true
        }
        val stateLock = Any()
        var finished = false
        var abandoned = false
        var result = false
        var failure: Throwable? = null
        val worker = Thread(
            {
                var ok = false
                var error: Throwable? = null
                try {
                    ok = TProxyService.TProxyStartService(path, fd)
                } catch (e: Throwable) {
                    error = e
                    if (e is UnsatisfiedLinkError) loaded = false
                }
                val stopSelf = synchronized(stateLock) {
                    result = ok
                    failure = error
                    finished = true
                    abandoned
                }
                if (stopSelf) {
                    LivingLog.log(
                        "TUN", "abandoned hev start returned, stopping its bridge",
                        mapOf("reason" to reason, "ok" to ok.toString()),
                    )
                    runCatching { TProxyService.TProxyStopService() }
                    running = false
                }
            },
            "hev-start",
        )
        worker.isDaemon = true
        starting = worker
        try {
            worker.start()
        } catch (e: Throwable) {
            if (starting === worker) starting = null
            throw e
        }
        val onMain = Looper.myLooper() == Looper.getMainLooper()
        if (!joinUntil(worker, if (onMain) 1_500L else 10_000L)) {
            synchronized(stateLock) { abandoned = true }
            LivingLog.log(
                "TUN", "hev start still running natively after the join timeout, worker kept",
                mapOf("reason" to reason, "callerFn" to callerFn),
            )
            return null
        }
        if (starting === worker) starting = null
        synchronized(stateLock) { failure }?.let { throw it }
        return synchronized(stateLock) { result }
    }

    /**
     * One native stop on a dedicated worker, joined with the
     * main/worker timeout pair. An existing stopping worker is
     * joined, never stacked beside: two native stops at once
     * is exactly what a hung first stop must not cause. True
     * when the native side is confirmed down afterwards.
     */
    private fun stopNativeBounded(reason: String): Boolean {
        val callerFn = LivingLog.callerName(1)
        val existing = stopping
        val worker = if (existing != null && existing.isAlive) {
            existing
        } else {
            Thread(
                {
                    if (ensureLoaded()) {
                        try {
                            TProxyService.TProxyStopService()
                        } catch (e: UnsatisfiedLinkError) {
                            loaded = false
                        } catch (e: Throwable) {
                        }
                    }
                },
                "hev-stop",
            ).also {
                stopping = it
                it.start()
            }
        }
        val onMain = Looper.myLooper() == Looper.getMainLooper()
        val stopStartedAt = System.currentTimeMillis()
        if (!joinUntil(worker, if (onMain) 1_500L else 10_000L)) {
            LivingLog.log(
                "TUN", "hev still stopping after the join timeout, worker kept",
                mapOf("reason" to reason, "callerFn" to callerFn),
            )
            return false
        }
        if (stopping === worker) stopping = null
        val down = !nativeRunning()
        LivingLog.log(
            "TUN", if (down) "hev stopped" else "hev stop returned with native side still up",
            mapOf(
                "reason" to reason, "callerFn" to callerFn,
                "stopMs" to (System.currentTimeMillis() - stopStartedAt).toString(),
            ),
        )
        return down
    }

    private fun nativeRunning(): Boolean {
        if (!ensureLoaded()) return false
        return try {
            TProxyService.TProxyIsRunning()
        } catch (e: UnsatisfiedLinkError) {
            loaded = false
            false
        } catch (e: Throwable) {
            false
        }
    }

    /**
     * A real IPv4 or IPv6 literal only: the YAML below
     * interpolates these values, so a charset-shaped string
     * like "999.999.999.999" or "1:2:3" must refuse here, not
     * reach the native parser. The shared validator is a
     * pure shape check; it never touches DNS.
     */
    private fun isIpLiteral(value: String): Boolean =
        Cleanness.isValidIpLiteral(value)

    /**
     * Joins [thread] until it dies or [timeoutMs] passes, whichever
     * first. An interrupt during the wait is remembered, the wait
     * continues to the same deadline, and the interrupt flag is
     * restored before returning, so cleanup is never aborted by a
     * shutdown signal and the signal is never swallowed either.
     * True when the thread finished.
     */
    private fun joinUntil(thread: Thread, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        var interrupted = false
        while (thread.isAlive) {
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0) break
            try {
                thread.join(remainingMs)
            } catch (e: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        return !thread.isAlive
    }

    /** tx_packets, tx_bytes, rx_packets, rx_bytes, in the C API's order. */
    fun stats(): LongArray? {
        if (!ensureLoaded()) return null
        return try {
            TProxyService.TProxyGetStats()
        } catch (e: UnsatisfiedLinkError) {
            loaded = false
            null
        } catch (e: Throwable) {
            null
        }
    }

    /** ZedSecure's generated YAML shape: tunnel, socks5, and the misc levers it pins. */
    private fun buildYaml(socksPort: Int, mtu: Int, ipv4: String, ipv6: String): String = buildString {
        appendLine("tunnel:")
        appendLine("  mtu: $mtu")
        appendLine("  ipv4: '$ipv4'")
        appendLine("  ipv6: '$ipv6'")
        appendLine("socks5:")
        appendLine("  port: $socksPort")
        appendLine("  address: 127.0.0.1")
        appendLine("  udp: 'udp'")
        appendLine("misc:")
        appendLine("  tcp-buffer-size: 131072")
        appendLine("  udp-recv-buffer-size: 262144")
        appendLine("  tcp-read-write-timeout: 300000")
        appendLine("  udp-read-write-timeout: 60000")
        appendLine("  log-level: warn")
    }
}
