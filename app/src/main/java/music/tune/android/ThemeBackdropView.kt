package music.tune.android

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RenderEffect
import android.graphics.Shader
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.SystemClock
import android.util.LruCache
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.core.graphics.ColorUtils
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal object ThemeParallaxMotion : SensorEventListener {
    private val listeners = linkedSetOf<(Float, Float) -> Unit>()
    private var sensorManager: SensorManager? = null
    private var sensor: Sensor? = null
    private var registered = false

    private val rotationMatrix = FloatArray(9)
    private val orientation = FloatArray(3)
    private var hasBaseline = false
    private var basePitch = 0f
    private var baseRoll = 0f
    private var smoothX = 0f
    private var smoothY = 0f

    fun subscribe(context: Context, listener: (Float, Float) -> Unit) {
        listeners.add(listener)
        listener(smoothX, smoothY)
        if (!registered) {
            val manager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
            val picked = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
                ?: manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
                ?: manager.getDefaultSensor(Sensor.TYPE_GRAVITY)
                ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                ?: return
            sensorManager = manager
            sensor = picked
            hasBaseline = false
            registered = manager.registerListener(this, picked, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    fun unsubscribe(listener: (Float, Float) -> Unit) {
        listeners.remove(listener)
        if (listeners.isEmpty() && registered) {
            sensorManager?.unregisterListener(this)
            registered = false
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val rawPitch: Float
        val rawRoll: Float
        when (event.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                SensorManager.getOrientation(rotationMatrix, orientation)
                rawPitch = orientation[1]
                rawRoll = orientation[2]
            }
            Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER -> {
                val ax = event.values.getOrNull(0) ?: 0f
                val ay = event.values.getOrNull(1) ?: 0f
                val az = event.values.getOrNull(2) ?: 1f
                rawRoll = -ax / max(abs(az) + abs(ay) * 0.35f, 3.5f)
                rawPitch = -ay / max(abs(az) + abs(ax) * 0.35f, 3.5f)
            }
            else -> return
        }
        if (!hasBaseline) {
            basePitch = rawPitch
            baseRoll = rawRoll
            hasBaseline = true
        } else {
            basePitch += (rawPitch - basePitch) * 0.015f
            baseRoll += (rawRoll - baseRoll) * 0.015f
        }
        val targetX = ((rawRoll - baseRoll) * 2.6f).coerceIn(-1f, 1f)
        val targetY = ((rawPitch - basePitch) * 2.6f).coerceIn(-1f, 1f)
        smoothX += (targetX - smoothX) * 0.14f
        smoothY += (targetY - smoothY) * 0.14f
        for (listener in listeners.toList()) {
            listener(smoothX, smoothY)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

private object ThemeBitmapCache {
    private val cache = object : LruCache<String, Bitmap>(28 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    fun get(key: String): Bitmap? = cache.get(key)

    fun put(key: String, bitmap: Bitmap) {
        if (cache.get(key) == null) cache.put(key, bitmap)
    }

    fun decodePoster(context: Context, resId: Int, maxDim: Int = 1440): Bitmap? {
        if (resId == 0) return null
        val key = "poster:$resId:$maxDim"
        get(key)?.let { return it }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeResource(context.resources, resId, bounds)
        var sample = 1
        while (max(bounds.outWidth / sample, bounds.outHeight / sample) > maxDim) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = BitmapFactory.decodeResource(context.resources, resId, opts) ?: return null
        put(key, bmp)
        return bmp
    }

    fun decodeBlurred(context: Context, resId: Int, bucket: Int): Bitmap? {
        if (resId == 0 || bucket <= 0) return decodePoster(context, resId)
        val key = "blur:$resId:$bucket"
        get(key)?.let { return it }
        val source = decodePoster(context, resId, 960) ?: return null
        val scale = (0.36f - bucket * 0.028f).coerceIn(0.14f, 0.36f)
        val w = (source.width * scale).roundToInt().coerceAtLeast(16)
        val h = (source.height * scale).roundToInt().coerceAtLeast(16)
        val small = Bitmap.createScaledBitmap(source, w, h, true)
        val blurred = stackBlur(small, radius = (bucket * 2 + 2).coerceIn(2, 18))
        put(key, blurred)
        return blurred
    }

    private fun stackBlur(sent: Bitmap, radius: Int): Bitmap {
        val bitmap = sent.copy(Bitmap.Config.ARGB_8888, true)
        val w = bitmap.width
        val h = bitmap.height
        val pix = IntArray(w * h)
        bitmap.getPixels(pix, 0, w, 0, 0, w, h)
        val wm = w - 1
        val hm = h - 1
        val wh = w * h
        val div = radius + radius + 1
        val r = IntArray(wh)
        val g = IntArray(wh)
        val b = IntArray(wh)
        val vmin = IntArray(max(w, h))
        var divsum = (div + 1) shr 1
        divsum *= divsum
        val dv = IntArray(256 * divsum)
        for (i in 0 until 256 * divsum) dv[i] = i / divsum
        var yw = 0
        var yi = 0
        val stack = Array(div) { IntArray(3) }
        val r1 = radius + 1
        for (y in 0 until h) {
            var rinsum = 0; var ginsum = 0; var binsum = 0
            var routsum = 0; var goutsum = 0; var boutsum = 0
            var rsum = 0; var gsum = 0; var bsum = 0
            for (i in -radius..radius) {
                val p = pix[yi + min(wm, max(i, 0))]
                val sir = stack[i + radius]
                sir[0] = (p and 0xff0000) shr 16
                sir[1] = (p and 0x00ff00) shr 8
                sir[2] = p and 0x0000ff
                val rbs = r1 - abs(i)
                rsum += sir[0] * rbs; gsum += sir[1] * rbs; bsum += sir[2] * rbs
                if (i > 0) { rinsum += sir[0]; ginsum += sir[1]; binsum += sir[2] }
                else { routsum += sir[0]; goutsum += sir[1]; boutsum += sir[2] }
            }
            var stackpointer = radius
            for (x in 0 until w) {
                r[yi] = dv[rsum]; g[yi] = dv[gsum]; b[yi] = dv[bsum]
                rsum -= routsum; gsum -= goutsum; bsum -= boutsum
                val stackstart = stackpointer - radius + div
                var sir = stack[stackstart % div]
                routsum -= sir[0]; goutsum -= sir[1]; boutsum -= sir[2]
                if (y == 0) vmin[x] = min(x + radius + 1, wm)
                val p = pix[yw + vmin[x]]
                sir[0] = (p and 0xff0000) shr 16; sir[1] = (p and 0x00ff00) shr 8; sir[2] = p and 0x0000ff
                rinsum += sir[0]; ginsum += sir[1]; binsum += sir[2]
                rsum += rinsum; gsum += ginsum; bsum += binsum
                stackpointer = (stackpointer + 1) % div
                sir = stack[stackpointer % div]
                routsum += sir[0]; goutsum += sir[1]; boutsum += sir[2]
                rinsum -= sir[0]; ginsum -= sir[1]; binsum -= sir[2]
                yi++
            }
            yw += w
        }
        for (x in 0 until w) {
            var rinsum = 0; var ginsum = 0; var binsum = 0
            var routsum = 0; var goutsum = 0; var boutsum = 0
            var rsum = 0; var gsum = 0; var bsum = 0
            var yp = -radius * w
            for (i in -radius..radius) {
                yi = max(0, yp) + x
                val sir = stack[i + radius]
                sir[0] = r[yi]; sir[1] = g[yi]; sir[2] = b[yi]
                val rbs = r1 - abs(i)
                rsum += r[yi] * rbs; gsum += g[yi] * rbs; bsum += b[yi] * rbs
                if (i > 0) { rinsum += sir[0]; ginsum += sir[1]; binsum += sir[2] }
                else { routsum += sir[0]; goutsum += sir[1]; boutsum += sir[2] }
                if (i < hm) yp += w
            }
            yi = x
            var stackpointer = radius
            for (y in 0 until h) {
                pix[yi] = (0xff000000.toInt()) or (dv[rsum] shl 16) or (dv[gsum] shl 8) or dv[bsum]
                rsum -= routsum; gsum -= goutsum; bsum -= boutsum
                val stackstart = stackpointer - radius + div
                var sir = stack[stackstart % div]
                routsum -= sir[0]; goutsum -= sir[1]; boutsum -= sir[2]
                if (x == 0) vmin[y] = min(y + r1, hm) * w
                val p = x + vmin[y]
                sir[0] = r[p]; sir[1] = g[p]; sir[2] = b[p]
                rinsum += sir[0]; ginsum += sir[1]; binsum += sir[2]
                rsum += rinsum; gsum += ginsum; bsum += binsum
                stackpointer = (stackpointer + 1) % div
                sir = stack[stackpointer % div]
                routsum += sir[0]; goutsum += sir[1]; boutsum += sir[2]
                rinsum -= sir[0]; ginsum -= sir[1]; binsum -= sir[2]
                yi += w
            }
        }
        bitmap.setPixels(pix, 0, w, 0, 0, w, h)
        return bitmap
    }
}

@SuppressLint("ViewConstructor")
@OptIn(UnstableApi::class)
internal class ThemeBackdropView(
    context: Context,
    private val playbackMotion: PlaybackMotion? = null,
) : FrameLayout(context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var loadJob: Job? = null
    private var resolved: ResolvedPageTheme? = null
    private var active = true
    private var playing = false
    private var extraDim = 0f
    private var dimAnimator: ValueAnimator? = null
    private var tiltX = 0f
    private var tiltY = 0f
    private var scrollOffsetPx = 0f
    private var subscribed = false

    private var posterBitmap: Bitmap? = null
    private var eyesBitmap: Bitmap? = null
    private var loadedPosterRes = 0
    private var loadedBlurBucket = -1
    private var loadedEyesRes = 0

    private var videoPlayer: ExoPlayer? = null
    private var videoFilePath: String? = null
    private var videoWidth = 0
    private var videoHeight = 0

    private val mediaLayer = FrameLayout(context).apply {
        isClickable = false
        isFocusable = false
    }

    private val videoTexture = TextureView(context).apply {
        visibility = View.GONE
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyVideoCrop() }
    }

    private val deepLayer = object : View(context) {
        private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
        }
        private val drawMatrix = Matrix()
        private var lastFilterKey = ""

        override fun onDraw(canvas: Canvas) {
            val theme = resolved ?: return
            if (!theme.active) return
            val bmp = posterBitmap ?: return
            val spec = theme.spec
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val overscan = 1f + 0.14f * theme.config.parallax
            val scale = max(w / bmp.width, h / bmp.height) * overscan
            val dw = bmp.width * scale
            val dh = bmp.height * scale
            val shiftMax = min(w, h) * 0.042f * theme.config.parallax
            val dx = (w - dw) * spec.focusX + tiltX * shiftMax * 0.55f
            val dy = (h - dh) * spec.focusY + tiltY * shiftMax * 0.55f - (scrollOffsetPx * 0.03f * theme.config.parallax).coerceIn(-h * 0.06f, h * 0.06f)

            val filterKey = "${spec.saturation}:${spec.contrast}"
            if (filterKey != lastFilterKey) {
                lastFilterKey = filterKey
                val satMatrix = ColorMatrix().apply { setSaturation(spec.saturation) }
                val c = spec.contrast
                val t = 128f * (1f - c)
                val contrastMatrix = ColorMatrix(
                    floatArrayOf(
                        c, 0f, 0f, 0f, t,
                        0f, c, 0f, 0f, t,
                        0f, 0f, c, 0f, t,
                        0f, 0f, 0f, 1f, 0f,
                    )
                )
                satMatrix.postConcat(contrastMatrix)
                bmpPaint.colorFilter = ColorMatrixColorFilter(satMatrix)
            }

            if (videoTexture.visibility != View.VISIBLE) {
                drawMatrix.reset()
                drawMatrix.setScale(scale, scale)
                drawMatrix.postTranslate(dx, dy)
                canvas.drawBitmap(bmp, drawMatrix, bmpPaint)
            }

            if (spec.eyesReactive && theme.config.reactive) {
                val eyes = eyesBitmap
                val sec = (SystemClock.uptimeMillis() % 100_000L) / 1000f
                val beat = if (playing) {
                    (0.55f + 0.45f * sin(sec * 6.2f) * sin(sec * 2.1f)).coerceIn(0.2f, 1f)
                } else {
                    0.22f + 0.12f * sin(sec * 1.15f)
                }
                if (eyes != null) {
                    val eyePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply {
                        alpha = ((0.38f + beat * 0.58f) * 255f).roundToInt().coerceIn(0, 255)
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
                    }
                    val eyeScale = max(w / eyes.width, h / eyes.height) * overscan
                    drawMatrix.reset()
                    drawMatrix.setScale(eyeScale, eyeScale)
                    drawMatrix.postTranslate(dx, dy)
                    canvas.drawBitmap(eyes, drawMatrix, eyePaint)
                }
                val moonX = dx + dw * 0.82f
                val moonY = dy + dh * 0.17f
                val moonR = min(dw, dh) * 0.25f
                glowPaint.shader = RadialGradient(
                    moonX, moonY, moonR.coerceAtLeast(1f),
                    intArrayOf(Color.argb((beat * 64).roundToInt(), 217, 235, 255), Color.TRANSPARENT),
                    null, Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(moonX, moonY, moonR, glowPaint)

                val lx = dx + dw * 0.7197f
                val ly = dy + dh * 0.2437f
                val rx = dx + dw * 0.7783f
                val ry = dy + dh * 0.3162f
                val er = min(dw, dh) * (0.042f + beat * 0.022f)
                drawEyeHalo(canvas, lx, ly, er, beat)
                drawEyeHalo(canvas, rx, ry, er * 0.82f, beat)
            }
        }

        private fun drawEyeHalo(canvas: Canvas, cx: Float, cy: Float, radius: Float, beat: Float) {
            glowPaint.shader = RadialGradient(
                cx, cy, radius.coerceAtLeast(1f),
                intArrayOf(
                    Color.argb((beat * 185).roundToInt(), 255, 210, 222),
                    Color.argb((beat * 115).roundToInt(), 255, 45, 85),
                    Color.TRANSPARENT,
                ),
                floatArrayOf(0f, 0.36f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawCircle(cx, cy, radius, glowPaint)
        }
    }

    private val atmosphereLayer = object : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val theme = resolved ?: return
            if (!theme.active) return
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val spec = theme.spec
            val shiftMax = min(w, h) * 0.068f * theme.config.parallax
            val ox = tiltX * shiftMax * 0.85f
            val oy = tiltY * shiftMax * 0.85f - (scrollOffsetPx * 0.055f * theme.config.parallax).coerceIn(-h * 0.09f, h * 0.09f)
            val sec = (SystemClock.uptimeMillis() % 120_000L) / 1000f

            when (theme.skin) {
                TuneSkin.AQUARIUM -> {
                    for (i in 0..2) {
                        val sway = sin(sec * (0.28f + i * 0.07f) + i * 1.9f) * w * 0.06f
                        val bx = w * (0.18f + i * 0.31f) + ox + sway
                        val beamW = w * (0.15f + (i % 2) * 0.06f)
                        path.reset()
                        path.moveTo(bx - beamW * 0.4f, -h * 0.08f)
                        path.lineTo(bx + beamW * 0.4f, -h * 0.08f)
                        path.lineTo(bx + beamW * 1.1f + ox * 0.4f, h * 0.88f + oy)
                        path.lineTo(bx - beamW * 0.1f + ox * 0.4f, h * 0.88f + oy)
                        path.close()
                        paint.shader = LinearGradient(
                            bx, 0f, bx, h * 0.85f,
                            intArrayOf(Color.argb(38, 128, 255, 240), Color.TRANSPARENT),
                            null, Shader.TileMode.CLAMP,
                        )
                        canvas.drawPath(path, paint)
                    }
                }
                TuneSkin.FRUTIGER_AERO -> {
                    val cx = w * 0.72f + ox
                    val cy = h * 0.16f + oy
                    paint.shader = RadialGradient(
                        cx, cy, max(w, h) * 0.56f,
                        intArrayOf(Color.argb(72, 210, 245, 255), Color.argb(26, 60, 175, 255), Color.TRANSPARENT),
                        floatArrayOf(0f, 0.42f, 1f), Shader.TileMode.CLAMP,
                    )
                    canvas.drawRect(0f, 0f, w, h, paint)
                    paint.shader = LinearGradient(
                        0f, oy * 0.5f, w * 0.9f, h * 0.52f + oy,
                        intArrayOf(Color.argb(38, 255, 255, 255), Color.argb(0, 255, 255, 255)),
                        null, Shader.TileMode.CLAMP,
                    )
                    canvas.drawRect(0f, 0f, w, h * 0.48f, paint)
                }
                TuneSkin.KOKOU_NO_SOUSEI -> {
                    val cx = w * 0.48f + ox
                    val cy = h * 0.34f + oy
                    paint.shader = RadialGradient(
                        cx, cy, max(w, h) * 0.62f,
                        intArrayOf(Color.argb(42, 200, 222, 240), Color.TRANSPARENT),
                        null, Shader.TileMode.CLAMP,
                    )
                    canvas.drawRect(0f, 0f, w, h, paint)
                }
                TuneSkin.EVERYTHING_WILL_FREEZE -> {
                    val cx = w * 0.5f + ox
                    val cy = h * 0.38f + oy
                    paint.shader = RadialGradient(
                        cx, cy, max(w, h) * 0.55f,
                        intArrayOf(Color.argb(28, 255, 255, 255), Color.TRANSPARENT),
                        null, Shader.TileMode.CLAMP,
                    )
                    canvas.drawRect(0f, 0f, w, h, paint)
                }
                TuneSkin.NIGHT_OF_KNIGHTS -> {
                    val cx = w * 0.78f + ox
                    val cy = h * 0.22f + oy
                    paint.shader = RadialGradient(
                        cx, cy, max(w, h) * 0.58f,
                        intArrayOf(Color.argb(48, 255, 48, 86), Color.argb(18, 120, 145, 255), Color.TRANSPARENT),
                        floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP,
                    )
                    canvas.drawRect(0f, 0f, w, h, paint)
                }
                TuneSkin.CLASSIC -> Unit
            }
            if (spec.aeroSheen > 0f) {
                paint.shader = LinearGradient(
                    0f, h * 0.75f + oy, 0f, h,
                    intArrayOf(Color.TRANSPARENT, ColorUtils.setAlphaComponent(spec.glowColor, (26 * spec.aeroSheen).roundToInt())),
                    null, Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, h * 0.72f, w, h, paint)
            }
        }
    }

    private val veilLayer = object : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val dimPaint = Paint()

        override fun onDraw(canvas: Canvas) {
            val theme = resolved ?: return
            if (!theme.active) return
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val spec = theme.spec
            if (spec.vignetteEdge > 0f) {
                paint.shader = RadialGradient(
                    w * spec.vignetteCenterX,
                    h * spec.vignetteCenterY,
                    max(w, h) * 0.85f,
                    intArrayOf(
                        Color.TRANSPARENT,
                        ColorUtils.setAlphaComponent(spec.dimColor, (spec.vignetteEdge * 220f).roundToInt().coerceIn(0, 235)),
                    ),
                    floatArrayOf(0.28f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, w, h, paint)
            }
            val combinedDim = (theme.config.dim + extraDim).coerceIn(0f, 0.94f)
            dimPaint.color = ColorUtils.setAlphaComponent(spec.dimColor, (combinedDim * 255f).roundToInt())
            canvas.drawRect(0f, 0f, w, h, dimPaint)
        }
    }

    private val particlesLayer = object : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

        override fun onDraw(canvas: Canvas) {
            val theme = resolved ?: return
            if (!theme.active || !theme.config.particles || theme.spec.particleKind == ThemeParticleKind.NONE) return
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val spec = theme.spec
            val sec = (SystemClock.uptimeMillis() % 600_000L) / 1000f
            val side = min(w, h)
            val count = spec.particleCount
            val parallaxStrength = theme.config.parallax
            val shiftBase = side * 0.095f * parallaxStrength

            for (i in 0 until count) {
                val n = i.toFloat()
                val farPlane = i % 2 == 0
                val depth = if (farPlane) 0.78f + hash(n + 19f) * 0.30f else 1.28f + hash(n + 23f) * 0.50f
                val depthAlpha = if (farPlane) 0.55f else 0.92f
                val px = tiltX * shiftBase * depth
                val py = tiltY * shiftBase * depth - (scrollOffsetPx * 0.09f * depth * parallaxStrength).coerceIn(-h * 0.14f, h * 0.14f)

                when (spec.particleKind) {
                    ThemeParticleKind.BUBBLES -> {
                        val period = 14f + hash(n) * 14f
                        val phase = frac(sec / period + hash(n + 7f))
                        val sway = (hash(n + 3f) * 2f - 1f) * 0.09f * w
                        val cx = hash(n + 5f) * w + sway * sin(phase * Math.PI.toFloat()) + px
                        val cy = h * 1.08f - phase * 1.18f * h + py
                        val r = side * 0.012f * (0.55f + hash(n + 11f) * 1.1f) * (0.75f + depth * 0.35f)
                        paint.style = Paint.Style.FILL
                        paint.color = ColorUtils.setAlphaComponent(spec.particleColor, (36 * depthAlpha).roundToInt())
                        canvas.drawCircle(cx, cy, r, paint)
                        rimPaint.strokeWidth = (r * 0.16f).coerceAtLeast(1f)
                        rimPaint.color = ColorUtils.setAlphaComponent(spec.particleColor, (120 * depthAlpha).roundToInt())
                        canvas.drawCircle(cx, cy, r, rimPaint)
                        paint.color = Color.argb((175 * depthAlpha).roundToInt(), 255, 255, 255)
                        canvas.drawCircle(cx - r * 0.34f, cy - r * 0.38f, (r * 0.23f).coerceAtLeast(1f), paint)
                    }
                    ThemeParticleKind.PETALS -> {
                        val period = 10f + hash(n) * 11f
                        val phase = frac(sec / period + hash(n + 7f))
                        val sway = (hash(n + 3f) * 2f - 1f) * 0.10f * w
                        val cx = hash(n + 5f) * w + sway * sin(phase * Math.PI.toFloat()) + px
                        val cy = phase * 1.20f * h - 0.08f * h + py
                        val r = side * 0.0095f * (0.6f + hash(n + 11f) * 1.15f) * (0.75f + depth * 0.35f)
                        val rot = (phase * 560f + hash(n + 9f) * 360f)
                        canvas.save()
                        canvas.translate(cx, cy)
                        canvas.rotate(rot)
                        paint.style = Paint.Style.FILL
                        paint.shader = LinearGradient(
                            -r, 0f, r, 0f,
                            Color.argb((210 * depthAlpha).roundToInt(), 255, 74, 107),
                            Color.argb((190 * depthAlpha).roundToInt(), 178, 0, 41),
                            Shader.TileMode.CLAMP,
                        )
                        canvas.drawOval(-r, -r * 0.54f, r, r * 0.54f, paint)
                        paint.shader = null
                        canvas.restore()
                    }
                    ThemeParticleKind.MIST -> {
                        val period = 18f + hash(n) * 16f
                        val phase = frac(sec / period + hash(n + 7f))
                        val cx = frac(hash(n + 5f) + phase * 0.25f) * w + px
                        val cy = hash(n + 13f) * h + sin(phase * 6.283f) * h * 0.04f + py
                        val r = side * 0.011f * (0.6f + hash(n + 11f) * 1.4f) * (0.8f + depth * 0.3f)
                        paint.shader = RadialGradient(
                            cx, cy, r.coerceAtLeast(1f),
                            intArrayOf(
                                ColorUtils.setAlphaComponent(spec.particleColor, (90 * depthAlpha).roundToInt()),
                                Color.TRANSPARENT,
                            ),
                            null, Shader.TileMode.CLAMP,
                        )
                        canvas.drawCircle(cx, cy, r, paint)
                        paint.shader = null
                    }
                    ThemeParticleKind.NONE -> Unit
                }
            }
        }

        private fun hash(n: Float): Float {
            val s = sin(n * 127.1f + 311.7f) * 43758.5453f
            return frac(s)
        }

        private fun frac(x: Float): Float = x - kotlin.math.floor(x)
    }

    private val frameLoop = object : Runnable {
        override fun run() {
            if (!shouldAnimate()) return
            val theme = resolved ?: return
            if (theme.config.particles && theme.spec.particleKind != ThemeParticleKind.NONE) {
                particlesLayer.invalidate()
            }
            if (theme.spec.eyesReactive && theme.config.reactive) {
                deepLayer.invalidate()
            }
            if (theme.skin == TuneSkin.AQUARIUM) {
                atmosphereLayer.invalidate()
            }
            postOnAnimationDelayed(this, 32L)
        }
    }

    init {
        isClickable = false
        isFocusable = false
        clipChildren = true
        mediaLayer.addView(deepLayer, LayoutParams(-1, -1))
        mediaLayer.addView(videoTexture, LayoutParams(-1, -1))
        addView(mediaLayer, LayoutParams(-1, -1))
        addView(atmosphereLayer, LayoutParams(-1, -1))
        addView(veilLayer, LayoutParams(-1, -1))
        addView(particlesLayer, LayoutParams(-1, -1))
        visibility = View.GONE
    }

    fun bind(theme: ResolvedPageTheme) {
        val previous = resolved
        resolved = theme
        if (!theme.active) {
            visibility = View.GONE
            stopLoop()
            unsubscribeSensor()
            releaseVideo()
            return
        }
        visibility = View.VISIBLE
        alpha = theme.config.intensity.coerceIn(0f, 1f)
        setBackgroundColor(theme.spec.dimColor)
        applyBlurEffect(theme.config.blur)
        ensureAssetsLoaded(theme)
        syncVideo(theme)
        val changedVisual = previous?.skin != theme.skin ||
            previous?.config?.dim != theme.config.dim ||
            previous?.config?.blur != theme.config.blur ||
            previous?.config?.parallax != theme.config.parallax ||
            previous?.config?.particles != theme.config.particles ||
            previous?.config?.reactive != theme.config.reactive
        if (changedVisual) {
            deepLayer.invalidate()
            atmosphereLayer.invalidate()
            veilLayer.invalidate()
            particlesLayer.invalidate()
        }
        syncLifecycle()
    }

    fun setExtraDim(dim: Float, animate: Boolean = true) {
        val target = dim.coerceIn(0f, 0.7f)
        if (abs(extraDim - target) < 0.002f) return
        dimAnimator?.cancel()
        if (!animate || !ValueAnimator.areAnimatorsEnabled() || !isAttachedToWindow) {
            extraDim = target
            veilLayer.invalidate()
            return
        }
        dimAnimator = ValueAnimator.ofFloat(extraDim, target).apply {
            duration = 260
            addUpdateListener {
                extraDim = it.animatedValue as Float
                veilLayer.invalidate()
            }
            start()
        }
    }

    fun setScrollOffset(px: Float) {
        if (abs(scrollOffsetPx - px) < 0.5f) return
        scrollOffsetPx = px
        if (resolved?.active == true) {
            applyVideoCrop()
            deepLayer.invalidate()
            atmosphereLayer.invalidate()
            particlesLayer.invalidate()
        }
    }

    fun setPlaying(isPlaying: Boolean) {
        if (playing == isPlaying) return
        playing = isPlaying
        if (resolved?.spec?.eyesReactive == true) {
            deepLayer.invalidate()
        }
    }

    fun setActive(isActive: Boolean) {
        if (active == isActive) return
        active = isActive
        syncLifecycle()
        resolved?.let { syncVideo(it) }
    }

    fun release() {
        dimAnimator?.cancel()
        loadJob?.cancel()
        stopLoop()
        unsubscribeSensor()
        releaseVideo()
        scope.cancel()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncLifecycle()
        resolved?.let { syncVideo(it) }
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        unsubscribeSensor()
        videoPlayer?.pause()
        super.onDetachedFromWindow()
    }

    private fun shouldAnimate(): Boolean {
        val theme = resolved ?: return false
        return active && isAttachedToWindow && theme.active && (playbackMotion?.enabled != false)
    }

    private fun syncLifecycle() {
        val theme = resolved
        if (theme != null && theme.active && active && isAttachedToWindow && theme.config.parallax > 0.01f && (playbackMotion?.enabled != false)) {
            if (!subscribed) {
                subscribed = true
                ThemeParallaxMotion.subscribe(context, tiltListener)
            }
        } else {
            unsubscribeSensor()
        }
        if (shouldAnimate() && (theme?.config?.particles == true || theme?.spec?.eyesReactive == true || theme?.skin == TuneSkin.AQUARIUM)) {
            removeCallbacks(frameLoop)
            postOnAnimation(frameLoop)
        } else {
            stopLoop()
        }
    }

    private val tiltListener: (Float, Float) -> Unit = { x, y ->
        if (abs(tiltX - x) > 0.002f || abs(tiltY - y) > 0.002f) {
            tiltX = x
            tiltY = y
            applyVideoCrop()
            deepLayer.invalidate()
            atmosphereLayer.invalidate()
            particlesLayer.invalidate()
        }
    }

    private fun unsubscribeSensor() {
        if (subscribed) {
            subscribed = false
            ThemeParallaxMotion.unsubscribe(tiltListener)
        }
    }

    private fun stopLoop() {
        removeCallbacks(frameLoop)
    }

    private fun applyBlurEffect(blur: Float) {
        if (Build.VERSION.SDK_INT >= 31) {
            val radius = (blur * 38f * resources.displayMetrics.density).coerceAtLeast(0f)
            mediaLayer.setRenderEffect(
                if (radius >= 1f) RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP) else null
            )
        }
    }

    private fun ensureAssetsLoaded(theme: ResolvedPageTheme) {
        val posterRes = theme.spec.posterRes
        val eyesRes = if (theme.spec.eyesReactive) theme.spec.eyesMaskRes else 0
        val blurBucket = if (Build.VERSION.SDK_INT >= 31) 0 else (theme.config.blur * 8f).roundToInt().coerceIn(0, 8)
        if (posterRes == loadedPosterRes && blurBucket == loadedBlurBucket && eyesRes == loadedEyesRes) return
        loadedPosterRes = posterRes
        loadedBlurBucket = blurBucket
        loadedEyesRes = eyesRes
        loadJob?.cancel()
        loadJob = scope.launch {
            val poster = withContext(Dispatchers.IO) {
                if (blurBucket > 0) ThemeBitmapCache.decodeBlurred(context, posterRes, blurBucket)
                else ThemeBitmapCache.decodePoster(context, posterRes)
            }
            val eyes = withContext(Dispatchers.IO) {
                if (eyesRes != 0) ThemeBitmapCache.decodePoster(context, eyesRes) else null
            }
            if (loadedPosterRes == posterRes && loadedBlurBucket == blurBucket && loadedEyesRes == eyesRes) {
                posterBitmap = poster
                eyesBitmap = eyes
                deepLayer.invalidate()
            }
        }
    }

    private fun syncVideo(theme: ResolvedPageTheme) {
        val wantVideo = theme.active &&
            theme.spec.hasLiveVideo &&
            theme.config.liveVideo &&
            active &&
            isAttachedToWindow &&
            (playbackMotion?.enabled != false) &&
            ThemeStore.isAquariumVideoReady(context)
        if (!wantVideo) {
            videoTexture.visibility = View.GONE
            videoPlayer?.pause()
            if (!theme.spec.hasLiveVideo || !theme.config.liveVideo) {
                releaseVideo()
            }
            deepLayer.invalidate()
            return
        }
        val file = ThemeStore.aquariumVideoFile(context)
        if (videoPlayer == null || videoFilePath != file.absolutePath) {
            releaseVideo()
            videoFilePath = file.absolutePath
            videoTexture.visibility = View.VISIBLE
            val exo = ExoPlayer.Builder(context)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                        .build(),
                    false,
                )
                .build()
            exo.volume = 0f
            exo.repeatMode = Player.REPEAT_MODE_ONE
            exo.setVideoTextureView(videoTexture)
            exo.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(size: VideoSize) {
                    videoWidth = size.width
                    videoHeight = size.height
                    applyVideoCrop()
                }
            })
            exo.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(file)))
            exo.prepare()
            exo.playWhenReady = true
            videoPlayer = exo
        } else {
            videoTexture.visibility = View.VISIBLE
            videoPlayer?.playWhenReady = true
        }
        deepLayer.invalidate()
    }

    private fun applyVideoCrop() {
        val theme = resolved ?: return
        if (videoTexture.visibility != View.VISIBLE) return
        val vw = videoTexture.width.toFloat()
        val vh = videoTexture.height.toFloat()
        if (vw <= 0f || vh <= 0f || videoWidth <= 0 || videoHeight <= 0) return
        val overscan = 1f + 0.14f * theme.config.parallax
        val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()
        val viewAspect = vw / vh
        var sx = overscan
        var sy = overscan
        if (videoAspect > viewAspect) {
            sx *= videoAspect / viewAspect
        } else {
            sy *= viewAspect / videoAspect
        }
        val shiftMax = min(vw, vh) * 0.042f * theme.config.parallax
        val tx = tiltX * shiftMax * 0.55f
        val ty = tiltY * shiftMax * 0.55f - (scrollOffsetPx * 0.03f * theme.config.parallax).coerceIn(-vh * 0.06f, vh * 0.06f)
        val matrix = Matrix().apply {
            setScale(sx, sy, vw / 2f, vh / 2f)
            postTranslate(tx, ty)
        }
        videoTexture.setTransform(matrix)
    }

    private fun releaseVideo() {
        videoPlayer?.setVideoTextureView(null)
        videoPlayer?.release()
        videoPlayer = null
        videoFilePath = null
        videoTexture.visibility = View.GONE
    }
}
