// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Noisemux (Zeptun), adaptation notes below
package dev.zeptun

import java.util.concurrent.locks.ReentrantLock

// The author's own Kotlin declaration for the Zeptun JNI bridge, copied from the
// Zeptun wiki (docs/wiki/Android.md). The JNI library registers its methods on
// exactly this class, dev.zeptun.Zeptun.
//
// Named adaptation at the load seam: the load is guarded and retried
// instead of throwing out of the object initializer. An unguarded
// System.loadLibrary in init turns a missing or wrong-ABI .so into an
// ExceptionInInitializerError on first touch and a NoClassDefFoundError
// on every touch after, so no caller could ever reach a fallback. Here
// the class always initializes, a failed load is remembered and retried
// on the next start attempt, and the safe wrappers below turn every
// native failure, UnsatisfiedLinkError included, into a plain refusal
// the service can fall back from, ZedSecure's ZepTunCore.start shape
// (catch Throwable, return false) moved into the shim.
//
// Named adaptation at the singleton seam: Zeptun is one native
// singleton, so the safe wrappers serialize every native call they
// own on one lock, a start refuses instead of running beside a stop
// or another start, and a stop is single-flight: the stopping worker
// is remembered here, across service instances, until it finishes,
// and every later stop joins that same worker instead of stacking a
// second nativeStop beside it or forgetting the first. A bounded
// stop join that times out is not proof the bridge is down; it
// returns false and the worker stays remembered, so the caller must
// keep the TUN fd open and must not start another bridge on it.
// Sections: native declarations and load guard, startSafe,
// stopBounded and stopSafe, then counter and version reads.
// Callers use the safe wrappers only; the raw externals bypass
// the load guard and the singleton lock.
object Zeptun {
    /**
     * Flow observer (WayOut adaptation, user order
     * 2026-12-24): the CI-built JNI bridge registers
     * zeptun_set_flow_callback before the engine starts and
     * forwards every new TCP/UDP tuple here, always proxying
     * as configured. Called inline on the engine worker
     * thread: enqueue only, never block, never throw.
     * Address arrays are raw 4 or 16 byte literals, ports
     * host order, protocol 6 or 17.
     */
    fun interface FlowHandler {
        fun onFlow(
            protocol: Int,
            source: ByteArray,
            sourcePort: Int,
            destination: ByteArray,
            destinationPort: Int,
        )
    }

    external fun nativeStart(
        service: Any?,
        fd: Int,
        config: String?,
        flowHandler: FlowHandler?,
    ): Int
    external fun nativeStop()
    external fun nativeVersion(): String
    external fun nativeCounter(index: Int): Long

    @Volatile
    private var loaded = false

    @Volatile
    var loadError: String? = null
        private set

    /** Serializes the native calls the safe wrappers own. */
    private val nativeLock = ReentrantLock()

    /** Guards [stopWorker] identity only; never held across a native call. */
    private val stopStateLock = Any()

    /** The one native stop in flight, remembered until it finishes. */
    @Volatile
    private var stopWorker: Thread? = null

    init {
        ensureLoaded()
    }

    /** Loads the JNI library once, retrying after a failure. True when loaded. */
    @Synchronized
    fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("zeptun-jni")
            loaded = true
            loadError = null
            true
        } catch (e: Throwable) {
            loadError = e.message ?: e.javaClass.simpleName
            false
        }
    }

    /** True while a native stop started through this shim is still running. */
    fun isStopInFlight(): Boolean = stopWorker?.isAlive == true

    /**
     * nativeStart with the load retried and every throw read as a
     * refusal code. Refuses with -1 when the library cannot load or
     * a stop is still in flight, and with -2 when another native
     * call holds the singleton, so a caller never starts beside a
     * stop and never reads an in-flight call as a clean refusal:
     * -2 means the bridge state is unproven and the TUN fd must be
     * kept until a stop proves it down.
     */
    fun startSafe(service: Any?, fd: Int, config: String?, flowHandler: FlowHandler? = null): Int {
        if (!ensureLoaded()) return -1
        if (isStopInFlight()) return -1
        if (!nativeLock.tryLock()) return -2
        return try {
            // A stop may have claimed the singleton between the
            // check above and the lock; it queues on the lock, and
            // starting now would run before that stop, on a bridge
            // the stop's owner already gave up. Refuse instead.
            if (isStopInFlight()) {
                -1
            } else {
                nativeStart(service, fd, config, flowHandler)
            }
        } catch (e: Throwable) {
            loadError = e.message ?: e.javaClass.simpleName
            -1
        } finally {
            nativeLock.unlock()
        }
    }

    /**
     * One native stop, single-flight and bounded. Spawns the stop
     * worker if none is running, otherwise joins the remembered
     * one; never stacks a second nativeStop and never forgets a
     * worker that outlived an earlier bound. True only when the
     * worker finished inside [timeoutMs], which is the proof the
     * bridge is down. False means still stopping: the caller must
     * keep the TUN fd open, because closing it lets the fd number
     * be reused under a bridge that may still read and write it.
     * A library that never loaded was never started through this
     * shim, so it is proven down without loading it just to stop.
     */
    fun stopBounded(timeoutMs: Long): Boolean {
        if (!loaded) return true
        val worker = synchronized(stopStateLock) {
            val existing = stopWorker
            if (existing != null && existing.isAlive) {
                existing
            } else {
                Thread({
                    nativeLock.lock()
                    try {
                        runCatching { nativeStop() }
                    } finally {
                        nativeLock.unlock()
                    }
                }, "zeptun-stop").also {
                    it.isDaemon = true
                    stopWorker = it
                    it.start()
                }
            }
        }
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L
        var interrupted = false
        while (worker.isAlive) {
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0) break
            try {
                worker.join(remainingMs)
            } catch (e: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        if (!worker.isAlive) {
            synchronized(stopStateLock) {
                if (stopWorker === worker) stopWorker = null
            }
            return true
        }
        return false
    }

    /**
     * Fire-and-forget bounded stop that never throws, even when
     * the library never loaded. It discards the [stopBounded]
     * verdict, so returning from stopSafe proves nothing about
     * shutdown: the native stop may still be running on its
     * remembered worker past the join bound. A caller that must
     * know the bridge is down before closing the TUN fd or
     * starting another bridge must call [stopBounded] and honor
     * its false, or ask [isStopInFlight], never read stopSafe
     * returning as proof.
     */
    fun stopSafe() {
        runCatching { stopBounded(STOP_JOIN_MS) }
    }

    /**
     * nativeCounter with the load retried and the singleton lock
     * taken only if free: a counter read during a start or stop
     * returns -1 instead of racing the native state or blocking
     * the watcher behind a hung stop. Callers must use this, not
     * the raw external, or the load guard does not cover them.
     */
    fun counterSafe(index: Int): Long {
        if (!ensureLoaded()) return -1L
        if (!nativeLock.tryLock()) return -1L
        return try {
            nativeCounter(index)
        } catch (e: Throwable) {
            loadError = e.message ?: e.javaClass.simpleName
            -1L
        } finally {
            nativeLock.unlock()
        }
    }

    fun versionSafe(): String {
        if (!ensureLoaded()) return "?"
        if (!nativeLock.tryLock()) return "?"
        return try {
            runCatching { nativeVersion() }.getOrDefault("?")
        } finally {
            nativeLock.unlock()
        }
    }

    /** ZedSecure's STOP_JOIN_MS, the bound on a stop join. */
    private const val STOP_JOIN_MS = 1_500L
}
