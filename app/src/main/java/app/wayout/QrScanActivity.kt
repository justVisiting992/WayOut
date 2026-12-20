// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.util.Size as TargetSize
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import app.wayout.engine.Engine
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * QR scanner, copied from PattNG's ScannerActivity (patterniha) and
 * adapted at the seam, each adaptation named:
 * - PattNG is Compose (CameraXViewfinder); WayOut is Views, so the
 *   preview is camera-view's PreviewView. The use cases, the
 *   resolution selector, KEEP_ONLY_LATEST, the single thread
 *   analyzer, the decode hints and the Y plane source are PattNG's,
 *   line for line.
 * - PattNG's ScannerViewModel only holds IDLE/ACTIVE and the photo
 *   decode path; this screen starts scanning at once after the
 *   camera permission (PattNG's checkAndRequestPermission(CAMERA)
 *   then startScan) and has no photo picker, so no view model.
 * - WayOut's MainActivity is a plain Activity with no
 *   ComponentActivity in the dependency set, so this activity owns
 *   a LifecycleRegistry for bindToLifecycle.
 * The result contract is PattNG's finished(): SCAN_RESULT extra,
 * RESULT_OK, finish.
 */
class QrScanActivity : Activity(), LifecycleOwner {

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(L10n.wrap(newBase))
    }

    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry

    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val foundResult = AtomicBoolean(false)
    private val cameraStarted = AtomicBoolean(false)
    // One reader per activity: MultiFormatReader is not thread safe,
    // and a recreated scanner must not share it with the old one's
    // still-running analyzer thread.
    private val qrReader = MultiFormatReader()
    // Analyzer scratch, reused frame to frame: the Y plane copy
    // below must not allocate a fresh array per camera frame.
    private var yScratch = ByteArray(0)
    private var lastTryHarderMs = 0L
    private var cameraProvider: ProcessCameraProvider? = null
    private lateinit var previewView: PreviewView

    // ---------------------------------------------------------- screen and lifecycle
    // Preview, overlay and label only; camera permission gates
    // the start. Rotation recreates the activity and its
    // reader, and a late camera provider for a dead instance
    // is dropped instead of binding a corpse.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        // Edge to edge: the preview and overlay fill the whole
        // window, cutout and navigation areas included. Padding
        // the root by the insets left a black band beside the
        // preview in landscape, the same letterbox root as the
        // menus. Only the label below takes inset padding.
        lateinit var label: TextView
        previewView = PreviewView(this)
        root.addView(
            previewView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        // Corner brackets ride the set theme's primary, dark
        // variant so they stay luminous over the camera feed in
        // every accent and mode.
        val cornerColor = DesignTokens.themedPalette(
            DesignTokens.ThemeMode.DARK, Engine.pureBlack(this), systemDark = true,
            DesignTokens.accentById(Engine.appAccentId(this)), this,
        ).primary
        root.addView(
            ScannerOverlayView(this, cornerColor).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        label = TextView(this).apply {
            text = L10n.t("Scan QR code")
            textSize = DesignTokens.Type.Body
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            contentDescription = L10n.t("Scan QR code. Point the camera at the code.")
        }
        val labelParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.CENTER
                // Below the scan box: the box is 62% of the smaller
                // window side, so its lower edge sits at 31% of it
                // under center; the label clears it by a margin. The
                // window side, not the full display, so split screen
                // and landscape place it under the box actually drawn.
                val density = resources.displayMetrics.density
                val smallerDp = minOf(
                    resources.configuration.screenWidthDp,
                    resources.configuration.screenHeightDp,
                )
                val smaller = if (smallerDp > 0) {
                    (smallerDp * density).toInt()
                } else {
                    minOf(
                        resources.displayMetrics.widthPixels,
                        resources.displayMetrics.heightPixels,
                    )
                }
                topMargin = (smaller * 0.31f).toInt() + dp(24)
            }
        root.addView(label, labelParams)
        root.setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or
                        WindowInsets.Type.displayCutout(),
                )
                label.setPadding(bars.left, 0, bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                label.setPadding(
                    insets.systemWindowInsetLeft, 0,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom,
                )
            }
            insets
        }
        root.textDirection = android.view.View.TEXT_DIRECTION_LOCALE
        setContentView(root)
        // PattNG startScan(): checkAndRequestPermission(CAMERA) { start }.
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    override fun onStart() {
        super.onStart()
        registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
    }

    override fun onResume() {
        super.onResume()
        registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    override fun onPause() {
        registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        super.onPause()
    }

    override fun onStop() {
        registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        super.onStop()
    }

    override fun onDestroy() {
        // PattNG CameraXPreview onDispose: unbindAll, shutdownNow.
        cameraStarted.set(false)
        runCatching { cameraProvider?.unbindAll() }
        cameraProvider = null
        analysisExecutor.shutdownNow()
        registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_CAMERA) return
        if (isFinishing || isDestroyed) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            Toast.makeText(this, L10n.t("Camera permission is needed to scan."), Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    // ---------------------------------------------------------- camera and decode
    // One analyzer thread, KEEP_ONLY_LATEST, scratch reused
    // per frame, TRY_HARDER throttled: scanning must not burn
    // a core beside the tunnel. First decode wins once and
    // returns through the result contract.
    /** PattNG CameraXPreview's DisposableEffect body, PreviewView seam aside. */
    private fun startCamera() {
        if (isFinishing || isDestroyed) return
        if (!cameraStarted.compareAndSet(false, true)) return
        val resolutionSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    TargetSize(1280, 720),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                ),
            )
            .build()

        val imageAnalysis = ImageAnalysis.Builder()
            .setResolutionSelector(resolutionSelector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .apply {
                setAnalyzer(analysisExecutor) { imageProxy ->
                    processImageProxy(imageProxy)
                }
            }

        val preview = Preview.Builder().build()
        preview.setSurfaceProvider(previewView.surfaceProvider)

        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener(
            {
                // The provider can land after rotation or a back
                // press destroyed this activity: binding then would
                // resurrect a dead lifecycle or crash. Drop it.
                if (isFinishing || isDestroyed) {
                    runCatching { cameraProviderFuture.get().unbindAll() }
                    return@addListener
                }
                try {
                    cameraProvider = cameraProviderFuture.get()
                    cameraProvider?.unbindAll()
                    cameraProvider?.bindToLifecycle(
                        this,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        imageAnalysis,
                    )
                } catch (e: Exception) {
                    cameraStarted.set(false)
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this, L10n.t("Camera could not start."), Toast.LENGTH_SHORT).show()
                        finish()
                    }
                }
            },
            ContextCompat.getMainExecutor(this),
        )
    }

    /** PattNG processImageProxy, verbatim logic. */
    private fun processImageProxy(imageProxy: ImageProxy) {
        if (foundResult.get()) {
            imageProxy.close()
            return
        }
        try {
            val width = imageProxy.width
            val height = imageProxy.height
            val yPlane = imageProxy.planes[0]
            val needed = yPlane.rowStride * (height - 1) + width
            if (yScratch.size < needed) yScratch = ByteArray(needed)
            val source = createYPlaneLuminanceSource(
                buffer = yPlane.buffer,
                width = width,
                height = height,
                rowStride = yPlane.rowStride,
                scratch = yScratch,
            )
            val binaryBitmap = BinaryBitmap(HybridBinarizer(source))
            // TRY_HARDER is the expensive road: it runs at most
            // about twice a second, plain decode on the frames
            // between, so a held code still lands at once and the
            // analyzer stops burning a core on every frame.
            val nowMs = android.os.SystemClock.uptimeMillis()
            val hints = if (nowMs - lastTryHarderMs >= TRY_HARDER_EVERY_MS) {
                lastTryHarderMs = nowMs
                DECODE_HINTS_HARD
            } else {
                DECODE_HINTS
            }
            val result = qrReader.decode(binaryBitmap, hints)
            val text = result.text
            if (!text.isNullOrEmpty() && foundResult.compareAndSet(false, true)) {
                runOnUiThread { finished(text) }
            }
        } catch (_: Exception) {
            // do nothing
        } finally {
            imageProxy.close()
        }
    }

    /** PattNG finished(): SCAN_RESULT extra, RESULT_OK, finish. */
    private fun finished(text: String) {
        if (isFinishing || isDestroyed) return
        val intent = Intent()
        intent.putExtra("SCAN_RESULT", text)
        setResult(RESULT_OK, intent)
        finish()
    }

    private fun dp(value: Int): Int {
        val metrics = resources.displayMetrics
        // Window width, not full display width (split screen).
        val widthDp = resources.configuration.screenWidthDp.toFloat()
            .takeIf { it > 0f } ?: (metrics.widthPixels / metrics.density)
        return (value * metrics.density * (widthDp / 411f).coerceIn(0.85f, 1.15f)).toInt()
    }

    companion object {
        private const val REQ_CAMERA = 7
        // Decode hints are constant; building the map per camera
        // frame was pure churn on the analyzer thread.
        private const val TRY_HARDER_EVERY_MS = 500L
        private val DECODE_HINTS = mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.CHARACTER_SET to "UTF-8",
        )
        private val DECODE_HINTS_HARD = mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.CHARACTER_SET to "UTF-8",
        )
    }
}

// ---------------------------------------------------------- luminance source and overlay
// Top-level helpers: the Y-plane source ZXing reads, then
// the dimmed-field overlay with its clear scan box.
/** PattNG createYPlaneLuminanceSource, verbatim. */
internal fun createYPlaneLuminanceSource(
    buffer: ByteBuffer,
    width: Int,
    height: Int,
    rowStride: Int,
    scratch: ByteArray? = null,
): PlanarYUVLuminanceSource {
    val bufferCopy = buffer.duplicate()
    // Only the rows ZXing reads: the last row needs its visible
    // width, not its padding, and the caller's scratch array is
    // reused instead of a fresh copy allocation per frame.
    val needed = (rowStride * (height - 1) + width)
        .coerceAtMost(bufferCopy.remaining())
    val bytes = if (scratch != null && scratch.size >= needed) {
        scratch
    } else {
        ByteArray(needed)
    }
    bufferCopy.get(bytes, 0, needed)
    // Camera HALs may pad each Y row. ZXing advances rows by dataWidth, so the
    // reported row stride must be used instead of the visible image width.
    return PlanarYUVLuminanceSource(
        bytes,
        rowStride,
        height,
        0,
        0,
        width,
        height,
        false,
    )
}

/**
 * PattNG ScannerOverlay in Views: dimmed field, clear center box,
 * themed corner brackets. Named adaptation: the box is a fraction
 * (62% of the smaller side) per WayOut's fraction layout rule,
 * where PattNG fixes 250dp; corner length and width keep PattNG's
 * 24dp and 3dp proportions of that box.
 */
private class ScannerOverlayView(
    context: android.content.Context,
    cornerColor: Int,
) : View(context) {
    private val dimPaint = Paint().apply { color = Color.argb(0x80, 0, 0, 0) }
    private val cornerPaint = Paint().apply {
        color = cornerColor
        style = Paint.Style.FILL
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val box = minOf(width, height) * 0.62f
        val left = (width - box) / 2f
        val top = (height - box) / 2f
        val right = left + box
        val bottom = top + box
        // Dim everything outside the box (PattNG clears the box out
        // of a full dim rect with BlendMode.Clear).
        canvas.drawRect(0f, 0f, width.toFloat(), top, dimPaint)
        canvas.drawRect(0f, bottom, width.toFloat(), height.toFloat(), dimPaint)
        canvas.drawRect(0f, top, left, bottom, dimPaint)
        canvas.drawRect(right, top, width.toFloat(), bottom, dimPaint)
        val cornerLength = box * (24f / 250f)
        val cornerWidth = box * (3f / 250f)
        // Four corners, two bars each, PattNG's arrangement.
        canvas.drawRect(left, top, left + cornerLength, top + cornerWidth, cornerPaint)
        canvas.drawRect(left, top, left + cornerWidth, top + cornerLength, cornerPaint)
        canvas.drawRect(right - cornerLength, top, right, top + cornerWidth, cornerPaint)
        canvas.drawRect(right - cornerWidth, top, right, top + cornerLength, cornerPaint)
        canvas.drawRect(left, bottom - cornerWidth, left + cornerLength, bottom, cornerPaint)
        canvas.drawRect(left, bottom - cornerLength, left + cornerWidth, bottom, cornerPaint)
        canvas.drawRect(right - cornerLength, bottom - cornerWidth, right, bottom, cornerPaint)
        canvas.drawRect(right - cornerWidth, bottom - cornerLength, right, bottom, cornerPaint)
    }
}
