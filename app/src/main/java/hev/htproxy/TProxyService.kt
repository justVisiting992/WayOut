// SPDX-License-Identifier: MIT
// Copyright (c) 2022 hev (hev-socks5-tunnel), ZedSecure shim, adaptation notes below
package hev.htproxy

// ZedSecure's vendored Kotlin shim for hev-socks5-tunnel, copied: the JNI
// library registers its natives on exactly this class and name (the upstream
// default in hev's Application.mk), so the declaration must match it
// method for method.
//
// Named adaptation at the load seam, same as dev.zeptun.Zeptun: the load
// is guarded and retried instead of throwing out of the object
// initializer, so a missing or wrong-ABI .so surfaces as an
// UnsatisfiedLinkError at the native call, where HevBridge already
// catches Throwable, instead of poisoning the class with
// ExceptionInInitializerError and then NoClassDefFoundError forever.
//
// HevBridge remains the owner of start and stop in the founded flow:
// it serializes them, remembers its stopping worker, and joins that
// worker instead of stacking a second native call. This shim adds
// only the load-guarded reads the service needs to judge proof: a
// bounded stop join that timed out is not proof the bridge is down,
// and isRunningSafe is how the service checks the native side
// itself before it closes the TUN fd or starts another bridge on
// it. A library that never loaded is not running, and checking
// must not load it just to ask. Sections: flow-guard seam and
// native declarations, load guard, then the safe running and
// stats reads. The raw externals are HevBridge's road only;
// other callers must not call them beside its serialization.
object TProxyService {
    // ZedSecure's flow-guard seam, copied with the hev-r6 upgrade:
    // the patched binary looks these two static methods up by name
    // in JNI_OnLoad and only starts its guard thread when
    // TProxyHasFlowCheck answers true at start time. WayOut keeps
    // flowCheck null (HevBridge resets it before every start), so
    // the guard stays fully off and every flow is allowed.
    @Volatile
    var flowCheck: FlowCheck? = null

    @Suppress("FunctionName")
    external fun TProxyStartService(configPath: String, fd: Int): Boolean

    @Suppress("FunctionName")
    external fun TProxyStopService(): Boolean

    @Suppress("FunctionName")
    external fun TProxyIsRunning(): Boolean

    @Suppress("FunctionName")
    external fun TProxyGetStats(): LongArray?

    @JvmStatic
    @Suppress("FunctionName")
    fun TProxyHasFlowCheck(): Boolean = flowCheck != null

    @JvmStatic
    @Suppress("FunctionName")
    fun TProxyAllowFlow(protocol: Int, source: ByteArray, sourcePort: Int, destination: ByteArray, destinationPort: Int): Boolean =
        flowCheck?.allow(protocol, source, sourcePort, destination, destinationPort) ?: true

    @Volatile
    private var loaded = false

    @Volatile
    var loadError: String? = null
        private set

    init {
        ensureLoaded()
    }

    /** Loads the JNI library once, retrying after a failure. True when loaded. */
    @Synchronized
    fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("hev-socks5-tunnel")
            loaded = true
            loadError = null
            true
        } catch (e: Throwable) {
            loadError = e.message ?: e.javaClass.simpleName
            false
        }
    }

    /**
     * The native side's own running verdict, load-guarded. False
     * when the library never loaded or the read throws, so a
     * caller judging stop proof never crashes on the check; a
     * caller that needs proof of down must also know its stop
     * worker finished, because this read alone cannot tell a
     * bridge that is down from one whose stop is still queued
     * behind a start.
     */
    fun isRunningSafe(): Boolean {
        if (!loaded) return false
        return runCatching { TProxyIsRunning() }.getOrDefault(false)
    }

    /** Stats with the load guarded; null when unreadable. */
    fun statsSafe(): LongArray? {
        if (!loaded) return null
        return runCatching { TProxyGetStats() }.getOrNull()
    }
}
