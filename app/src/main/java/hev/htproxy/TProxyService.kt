package hev.htproxy

// ZedSecure's vendored Kotlin shim for hev-socks5-tunnel, copied: the JNI
// library registers its natives on exactly this class and name (the upstream
// default in hev's Application.mk), so the declaration must match it
// method for method.
object TProxyService {
    @Suppress("FunctionName")
    external fun TProxyStartService(configPath: String, fd: Int): Boolean

    @Suppress("FunctionName")
    external fun TProxyStopService(): Boolean

    @Suppress("FunctionName")
    external fun TProxyIsRunning(): Boolean

    @Suppress("FunctionName")
    external fun TProxyGetStats(): LongArray?

    init {
        System.loadLibrary("hev-socks5-tunnel")
    }
}
