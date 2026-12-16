package music.tune.android

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

@SuppressLint("ViewConstructor")
internal class IconCropView(
    context: Context,
    private val onCropChanged: () -> Unit,
) : View(context) {
    var onZoomChanged: ((Float) -> Unit)? = null
    private var source: Bitmap? = null
    private var rotationSteps = 0
    private var zoom = 1f
    private var centerX = 0.5f
    private var centerY = 0.5f
    private var dragging = false
    private var lastX = 0f
    private var lastY = 0f
    private var activePointerId = MotionEvent.INVALID_POINTER_ID

    private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 2f
        color = 0xe6ffffff.toInt()
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density
        color = 0x55ffffff
    }
    private val safePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 1.4f
        color = 0x99facc15.toInt()
    }
    private val clipPath = Path()
    private val cropRect = RectF()
    private val drawMatrix = Matrix()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoom = (zoom * detector.scaleFactor).coerceIn(1f, 5f)
                clampCenter()
                onZoomChanged?.invoke(zoom)
                invalidate()
                return true
            }
        },
    )

    fun setBitmap(bitmap: Bitmap) {
        source = bitmap
        rotationSteps = 0
        zoom = 1f
        centerX = 0.5f
        centerY = 0.5f
        onZoomChanged?.invoke(zoom)
        invalidate()
        onCropChanged()
    }

    fun setZoom(value: Float, notifyPreview: Boolean = true) {
        val next = value.coerceIn(1f, 5f)
        if (abs(next - zoom) < 0.001f) return
        zoom = next
        clampCenter()
        invalidate()
        if (notifyPreview) onCropChanged()
    }

    fun rotate90() {
        rotationSteps = (rotationSteps + 1) % 4
        centerX = 0.5f
        centerY = 0.5f
        invalidate()
        onCropChanged()
    }

    fun resetCrop() {
        rotationSteps = 0
        zoom = 1f
        centerX = 0.5f
        centerY = 0.5f
        onZoomChanged?.invoke(zoom)
        invalidate()
        onCropChanged()
    }

    fun extractCroppedBitmap(outputSize: Int = 512): Bitmap? {
        val raw = source ?: return null
        val rotated = if (rotationSteps == 0) raw else {
            val m = Matrix().apply { postRotate(rotationSteps * 90f) }
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
        }
        val bw = rotated.width.toFloat()
        val bh = rotated.height.toFloat()
        val minDim = min(bw, bh)
        val visibleSize = (minDim / zoom).coerceAtLeast(8f)
        val halfW = (visibleSize / 2f) / bw
        val halfH = (visibleSize / 2f) / bh
        val cx = CustomIconMath.clampCropCenter(centerX, halfW) * bw
        val cy = CustomIconMath.clampCropCenter(centerY, halfH) * bh
        val left = (cx - visibleSize / 2f).coerceIn(0f, (bw - visibleSize).coerceAtLeast(0f))
        val top = (cy - visibleSize / 2f).coerceIn(0f, (bh - visibleSize).coerceAtLeast(0f))

        val result = Bitmap.createBitmap(outputSize, outputSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val srcRect = RectF(left, top, left + visibleSize, top + visibleSize)
        val dstRect = RectF(0f, 0f, outputSize.toFloat(), outputSize.toFloat())
        val m = Matrix().apply { setRectToRect(srcRect, dstRect, Matrix.ScaleToFit.FILL) }
        canvas.drawBitmap(rotated, m, imagePaint)
        if (rotated !== raw) rotated.recycle()
        return result
    }

    private fun orientedDimensions(): Pair<Float, Float> {
        val raw = source ?: return 1f to 1f
        return if (rotationSteps % 2 == 0) {
            raw.width.toFloat() to raw.height.toFloat()
        } else {
            raw.height.toFloat() to raw.width.toFloat()
        }
    }

    private fun clampCenter() {
        val (bw, bh) = orientedDimensions()
        val minDim = min(bw, bh)
        val visible = minDim / zoom
        centerX = CustomIconMath.clampCropCenter(centerX, (visible * 0.5f) / bw)
        centerY = CustomIconMath.clampCropCenter(centerY, (visible * 0.5f) / bh)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val side = min(w, h) * 0.84f
        val left = (w - side) * 0.5f
        val top = (h - side) * 0.5f
        cropRect.set(left, top, left + side, top + side)

        val raw = source
        if (raw != null) {
            val (bw, bh) = orientedDimensions()
            val minDim = min(bw, bh)
            val baseScale = side / minDim
            val totalScale = baseScale * zoom
            drawMatrix.reset()
            drawMatrix.postTranslate(-raw.width * 0.5f, -raw.height * 0.5f)
            drawMatrix.postRotate(rotationSteps * 90f)
            drawMatrix.postTranslate(bw * 0.5f, bh * 0.5f)
            drawMatrix.postTranslate(-centerX * bw, -centerY * bh)
            drawMatrix.postScale(totalScale, totalScale)
            drawMatrix.postTranslate(cropRect.centerX(), cropRect.centerY())
            canvas.drawBitmap(raw, drawMatrix, imagePaint)
        }

        val r = side * 0.22f
        clipPath.reset()
        clipPath.addRect(0f, 0f, w, h, Path.Direction.CW)
        clipPath.addRoundRect(cropRect, r, r, Path.Direction.CCW)
        canvas.drawPath(clipPath, dimPaint)

        canvas.drawRoundRect(cropRect, r, r, borderPaint)
        canvas.drawCircle(cropRect.centerX(), cropRect.centerY(), side * 0.34f, safePaint)

        if (dragging) {
            for (i in 1..2) {
                val x = cropRect.left + side * i / 3f
                val y = cropRect.top + side * i / 3f
                canvas.drawLine(x, cropRect.top, x, cropRect.bottom, gridPaint)
                canvas.drawLine(cropRect.left, y, cropRect.right, y, gridPaint)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (source == null) return false
        parent?.requestDisallowInterceptTouchEvent(true)
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                lastX = event.x
                lastY = event.y
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(activePointerId)
                if (idx >= 0 && !scaleDetector.isInProgress) {
                    val x = event.getX(idx)
                    val y = event.getY(idx)
                    val dx = x - lastX
                    val dy = y - lastY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging && cropRect.width() > 0f) {
                        val (bw, bh) = orientedDimensions()
                        val minDim = min(bw, bh)
                        val visible = minDim / zoom
                        val normPerPxX = (visible / cropRect.width()) / bw
                        val normPerPxY = (visible / cropRect.height()) / bh
                        centerX -= dx * normPerPxX
                        centerY -= dy * normPerPxY
                        clampCenter()
                        invalidate()
                    }
                    lastX = x
                    lastY = y
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val pointerIndex = event.actionIndex
                if (event.getPointerId(pointerIndex) == activePointerId) {
                    val newIdx = if (pointerIndex == 0) 1 else 0
                    if (newIdx < event.pointerCount) {
                        activePointerId = event.getPointerId(newIdx)
                        lastX = event.getX(newIdx)
                        lastY = event.getY(newIdx)
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                dragging = false
                activePointerId = MotionEvent.INVALID_POINTER_ID
                invalidate()
                onCropChanged()
            }
        }
        return true
    }

    companion object {
        fun decodeBitmapFromUri(context: Context, uri: Uri, maxDim: Int = 1280): Bitmap? {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    val src = ImageDecoder.createSource(context.contentResolver, uri)
                    return ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        val w = info.size.width
                        val h = info.size.height
                        val longest = max(w, h)
                        if (longest > maxDim && w > 0 && h > 0) {
                            val scale = maxDim.toFloat() / longest.toFloat()
                            decoder.setTargetSize(
                                (w * scale).roundToInt().coerceAtLeast(1),
                                (h * scale).roundToInt().coerceAtLeast(1),
                            )
                        }
                    }
                } catch (_: Throwable) {
                    // Fall through to single-read ByteArray decode for quirky providers
                }
            }
            return try {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
                if (bytes.isEmpty()) return null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
                var sample = 1
                while (max(bounds.outWidth, bounds.outHeight) / sample > maxDim * 2) {
                    sample *= 2
                }
                BitmapFactory.decodeByteArray(
                    bytes,
                    0,
                    bytes.size,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                )
            } catch (_: Throwable) {
                null
            }
        }
    }
}
