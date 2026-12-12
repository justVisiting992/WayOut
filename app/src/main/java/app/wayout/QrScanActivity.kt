package app.wayout

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.util.Size as TargetSize
import android.view.Gravity
import android.view.View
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

    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry

    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val foundResult = AtomicBoolean(false)
    private var cameraProvider: ProcessCameraProvider? = null
    private lateinit var previewView: PreviewView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        previewView = PreviewView(this)
        root.addView(
            previewView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(
            ScannerOverlayView(this),
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(
            TextView(this).apply {
                text = "Scan QR code"
                textSize = 15f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            },
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.CENTER
                // Below the scan box: the box is 62% of the smaller
                // screen side, so its lower edge sits at 31% of it
                // under center; the label clears it by a margin.
                val smaller = minOf(
                    resources.displayMetrics.widthPixels,
                    resources.displayMetrics.heightPixels,
                )
                topMargin = (smaller * 0.31f).toInt() + dp(24)
            },
        )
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
        cameraProvider?.unbindAll()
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
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            Toast.makeText(this, "Camera permission is needed to scan.", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    /** PattNG CameraXPreview's DisposableEffect body, PreviewView seam aside. */
    private fun startCamera() {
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
                    Toast.makeText(this, "Camera could not start.", Toast.LENGTH_SHORT).show()
                    finish()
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
            val source = createYPlaneLuminanceSource(
                buffer = yPlane.buffer,
                width = width,
                height = height,
                rowStride = yPlane.rowStride,
            )
            val binaryBitmap = BinaryBitmap(HybridBinarizer(source))
            val hints = mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true,
                DecodeHintType.CHARACTER_SET to "UTF-8",
            )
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
        val intent = Intent()
        intent.putExtra("SCAN_RESULT", text)
        setResult(RESULT_OK, intent)
        finish()
    }

    private fun dp(value: Int): Int {
        val metrics = resources.displayMetrics
        val widthDp = metrics.widthPixels / metrics.density
        return (value * metrics.density * (widthDp / 411f).coerceIn(0.85f, 1.15f)).toInt()
    }

    companion object {
        private const val REQ_CAMERA = 7
        // PattNG keeps one file-level MultiFormatReader.
        private val qrReader = MultiFormatReader()
    }
}

/** PattNG createYPlaneLuminanceSource, verbatim. */
internal fun createYPlaneLuminanceSource(
    buffer: ByteBuffer,
    width: Int,
    height: Int,
    rowStride: Int,
): PlanarYUVLuminanceSource {
    val bufferCopy = buffer.duplicate()
    val bytes = ByteArray(bufferCopy.remaining())
    bufferCopy.get(bytes)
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
 * green corner brackets. Named adaptation: the box is a fraction
 * (62% of the smaller side) per WayOut's fraction layout rule,
 * where PattNG fixes 250dp; corner length and width keep PattNG's
 * 24dp and 3dp proportions of that box.
 */
private class ScannerOverlayView(context: android.content.Context) : View(context) {
    private val dimPaint = Paint().apply { color = Color.argb(0x80, 0, 0, 0) }
    private val cornerPaint = Paint().apply {
        color = 0xFF4CAF50.toInt()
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
