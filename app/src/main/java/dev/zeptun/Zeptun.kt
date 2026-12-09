package dev.zeptun

// The author's own Kotlin declaration for the Zeptun JNI bridge, copied from the
// Zeptun wiki (docs/wiki/Android.md). The JNI library registers its methods on
// exactly this class, dev.zeptun.Zeptun.
object Zeptun {
    external fun nativeStart(service: Any?, fd: Int, config: String?): Int
    external fun nativeStop()
    external fun nativeVersion(): String
    external fun nativeCounter(index: Int): Long

    init {
        System.loadLibrary("zeptun-jni")
    }
}
