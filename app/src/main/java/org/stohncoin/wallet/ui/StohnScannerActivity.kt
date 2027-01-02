package org.stohncoin.wallet.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.AttributeSet
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.journeyapps.barcodescanner.CaptureActivity
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import org.stohncoin.wallet.R

/**
 * Full-screen portrait QR scanner with the controls the wallet needs: close, scan an image from
 * the gallery, and toggle the torch. Four rounded corners mark the scan frame over the preview.
 */
@SuppressLint("ExifInterface")
class StohnScannerActivity : CaptureActivity() {
    private lateinit var barcodeView: DecoratedBarcodeView
    private lateinit var torchButton: ImageButton
    private var torchOn = false
    private var galleryRunning = false

    override fun initializeContent(): DecoratedBarcodeView {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        setContentView(R.layout.activity_stohn_scanner)
        barcodeView = findViewById(R.id.scanner_barcode_view)
        barcodeView.viewFinder.visibility = View.GONE
        barcodeView.statusView.visibility = View.GONE

        val root = findViewById<View>(R.id.scanner_root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)

        findViewById<ImageButton>(R.id.scanner_close).setOnClickListener {
            setResult(Activity.RESULT_CANCELED)
            finish()
        }
        findViewById<ImageButton>(R.id.scanner_gallery).setOnClickListener { openGallery() }
        torchButton = findViewById(R.id.scanner_torch)
        torchButton.setOnClickListener { toggleTorch() }
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)) {
            torchButton.isEnabled = false
            torchButton.alpha = 0.4f
        }
        updateTorchButton()
        return barcodeView
    }

    private fun toggleTorch() {
        val next = !torchOn
        runCatching { barcodeView.barcodeView.setTorch(next) }
            .onSuccess {
                torchOn = next
                updateTorchButton()
            }
            .onFailure {
                Toast.makeText(this, "Unable to switch the flashlight", Toast.LENGTH_SHORT).show()
            }
    }

    private fun updateTorchButton() {
        // The icon names the action: a torch while off, a crossed-out torch while on.
        torchButton.setImageResource(if (torchOn) R.drawable.ic_scanner_torch_off else R.drawable.ic_scanner_torch_on)
        torchButton.contentDescription = if (torchOn) "Turn flashlight off" else "Turn flashlight on"
    }

    private fun openGallery() {
        val intents = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Intent(MediaStore.ACTION_PICK_IMAGES).apply { type = "image/*" })
            }
            add(
                Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "image/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                }
            )
        }
        for (intent in intents) {
            if (runCatching { startActivityForResult(intent, REQUEST_PICK_IMAGE) }.isSuccess) return
        }
        Toast.makeText(this, "No gallery app is available", Toast.LENGTH_SHORT).show()
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PICK_IMAGE || resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        if (galleryRunning) return
        galleryRunning = true
        Thread {
            val text = runCatching { readQrFromImage(uri) }.getOrNull()
            runOnUiThread {
                galleryRunning = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (text.isNullOrBlank()) {
                    Toast.makeText(this, "No QR code found in that image", Toast.LENGTH_SHORT).show()
                } else {
                    finishWithQr(text)
                }
            }
        }.start()
    }

    private fun finishWithQr(text: String) {
        val result = Intent().apply {
            putExtra("SCAN_RESULT", text)
            putExtra("SCAN_RESULT_FORMAT", BarcodeFormat.QR_CODE.name)
        }
        setResult(Activity.RESULT_OK, result)
        finish()
    }

    private fun readQrFromImage(uri: Uri): String? {
        val resolver = contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = gallerySampleSize(bounds.outWidth, bounds.outHeight)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val orientation = runCatching {
            resolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
        val bitmap = applyExifOrientation(decoded, orientation)
        return try {
            decodeQr(bitmap)
        } finally {
            if (bitmap !== decoded) decoded.recycle()
            bitmap.recycle()
        }
    }

    private companion object {
        const val REQUEST_PICK_IMAGE = 4107
    }
}

/** Downscales a gallery image before decoding, so a large camera photo does not exhaust memory. */
internal fun gallerySampleSize(width: Int, height: Int, maxSide: Int = 1600): Int {
    if (width <= 0 || height <= 0 || maxSide <= 0) return 1
    var sample = 1
    while (maxOf(width, height) / sample > maxSide) sample *= 2
    return sample
}

/** Decodes the first QR code found in [bitmap], or null when the image has none. */
internal fun decodeQr(bitmap: Bitmap): String? {
    if (bitmap.width <= 0 || bitmap.height <= 0) return null
    val width = bitmap.width
    val height = bitmap.height
    val pixels = IntArray(width * height)
    bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
    val hints = mapOf(
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)
    )
    val source = RGBLuminanceSource(width, height, pixels)
    val readings = listOf(
        BinaryBitmap(HybridBinarizer(source)),
        BinaryBitmap(GlobalHistogramBinarizer(source))
    )
    for (binary in readings) {
        val result = runCatching { MultiFormatReader().decode(binary, hints) }.getOrNull()
        if (result != null && !result.text.isNullOrBlank()) return result.text
    }
    return null
}

private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> {
            matrix.postRotate(90f)
            matrix.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_TRANSVERSE -> {
            matrix.postRotate(270f)
            matrix.postScale(-1f, 1f)
        }
        else -> return bitmap
    }
    return runCatching {
        Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }.getOrDefault(bitmap)
}

/** Draws the dimmed area and the four rounded white corners of the scan frame. */
class ScannerOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private val scrimPaint = Paint().apply { color = Color.argb(150, 0, 0, 0) }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 5f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val cornerPath = Path()
    private val cornerRect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val width = width.toFloat()
        val height = height.toFloat()
        val frame = minOf(width, height) * 0.72f
        val left = (width - frame) / 2f
        val top = (height - frame) / 2f
        val right = left + frame
        val bottom = top + frame

        canvas.drawRect(0f, 0f, width, top, scrimPaint)
        canvas.drawRect(0f, bottom, width, height, scrimPaint)
        canvas.drawRect(0f, top, left, bottom, scrimPaint)
        canvas.drawRect(right, top, width, bottom, scrimPaint)

        val arm = minOf(frame * 0.16f, 46f * density)
        val radius = minOf(arm * 0.55f, 18f * density)
        cornerPath.reset()
        // Top-left corner.
        cornerPath.moveTo(left, top + arm)
        cornerPath.lineTo(left, top + radius)
        cornerRect.set(left, top, left + 2f * radius, top + 2f * radius)
        cornerPath.arcTo(cornerRect, 180f, 90f, false)
        cornerPath.lineTo(left + arm, top)
        // Top-right corner.
        cornerPath.moveTo(right - arm, top)
        cornerPath.lineTo(right - radius, top)
        cornerRect.set(right - 2f * radius, top, right, top + 2f * radius)
        cornerPath.arcTo(cornerRect, 270f, 90f, false)
        cornerPath.lineTo(right, top + arm)
        // Bottom-right corner.
        cornerPath.moveTo(right, bottom - arm)
        cornerPath.lineTo(right, bottom - radius)
        cornerRect.set(right - 2f * radius, bottom - 2f * radius, right, bottom)
        cornerPath.arcTo(cornerRect, 0f, 90f, false)
        cornerPath.lineTo(right - arm, bottom)
        // Bottom-left corner.
        cornerPath.moveTo(left + arm, bottom)
        cornerPath.lineTo(left + radius, bottom)
        cornerRect.set(left, bottom - 2f * radius, left + 2f * radius, bottom)
        cornerPath.arcTo(cornerRect, 90f, 90f, false)
        cornerPath.lineTo(left, bottom - arm)
        canvas.drawPath(cornerPath, cornerPaint)
    }
}
