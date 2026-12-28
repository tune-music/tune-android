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
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.LruCache
import android.view.Choreographer
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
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
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal object ThemeParallaxMotion : SensorEventListener {
    private var subscriberCount = 0
    private var sensorManager: SensorManager? = null
    private var registered = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val wakeListeners = CopyOnWriteArraySet<() -> Unit>()

    private val rotationMatrix = FloatArray(9)
    private val orientation = FloatArray(3)
    private var hasBaseline = false
    private var basePitch = 0f
    private var baseRoll = 0f
    private var lastWokeX = 0f
    private var lastWokeY = 0f

    @Volatile var targetX = 0f
        private set
    @Volatile var targetY = 0f
        private set

    fun retain(context: Context, onMotionWake: (() -> Unit)? = null) {
        if (onMotionWake != null) wakeListeners.add(onMotionWake)
        subscriberCount += 1
        if (!registered && subscriberCount > 0) {
            val manager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
            val picked = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
                ?: manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
                ?: manager.getDefaultSensor(Sensor.TYPE_GRAVITY)
                ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                ?: return
            sensorManager = manager
            hasBaseline = false
            registered = manager.registerListener(this, picked, SensorManager.SENSOR_DELAY_UI)
        }
    }

    fun release(onMotionWake: (() -> Unit)? = null) {
        if (onMotionWake != null) wakeListeners.remove(onMotionWake)
        subscriberCount = (subscriberCount - 1).coerceAtLeast(0)
        if (subscriberCount == 0 && registered) {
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
            basePitch += (rawPitch - basePitch) * 0.004f
            baseRoll += (rawRoll - baseRoll) * 0.004f
        }
        val nextX = ((rawRoll - baseRoll) * 2.8f).coerceIn(-1f, 1f)
        val nextY = ((rawPitch - basePitch) * 2.8f).coerceIn(-1f, 1f)
        targetX = nextX
        targetY = nextY
        if (abs(nextX - lastWokeX) > 0.012f || abs(nextY - lastWokeY) > 0.012f) {
            lastWokeX = nextX
            lastWokeY = nextY
            if (wakeListeners.isNotEmpty()) {
                mainHandler.post {
                    for (listener in wakeListeners) listener()
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

private object ThemeBitmapCache {
    private val cache = object : LruCache<String, Bitmap>(36 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }
    private val sprites = HashMap<String, Bitmap>()

    fun peek(resId: Int, bucket: Int, maxDim: Int = 1600): Bitmap? {
        if (resId == 0) return null
        val key = if (bucket <= 0) "img:$resId:$maxDim" else "blur:$resId:$bucket"
        return cache.get(key)
    }

    fun decode(context: Context, resId: Int, maxDim: Int = 1600): Bitmap? {
        if (resId == 0) return null
        val key = "img:$resId:$maxDim"
        cache.get(key)?.let { return it }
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
        cache.put(key, bmp)
        return bmp
    }

    fun decodeBlurred(context: Context, resId: Int, bucket: Int): Bitmap? {
        if (resId == 0 || bucket <= 0) return decode(context, resId)
        val clamped = bucket.coerceIn(1, 12)
        val key = "blur:$resId:$clamped"
        cache.get(key)?.let { return it }
        val source = decode(context, resId, 480) ?: return null
        val maxSide = max(source.width, source.height).toFloat()
        val targetMax = (420f - clamped * 16f).coerceIn(220f, 420f)
        val scale = (targetMax / maxSide).coerceAtMost(1f)
        val w = (source.width * scale).roundToInt().coerceAtLeast(16)
        val h = (source.height * scale).roundToInt().coerceAtLeast(16)
        val small = Bitmap.createScaledBitmap(source, w, h, true)
        val out = stackBlur(small, radius = (clamped * 2 + 1).coerceIn(1, 22))
        cache.put(key, out)
        return out
    }

    fun sprite(kind: ThemeParticleKind, color: Int): Bitmap? {
        if (kind == ThemeParticleKind.NONE) return null
        val key = "${kind.name}:$color"
        sprites[key]?.let { return it }
        val size = 40
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val c = size / 2f
        val r = size * 0.42f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        when (kind) {
            ThemeParticleKind.BUBBLES -> {
                paint.style = Paint.Style.FILL
                paint.color = ColorUtils.setAlphaComponent(color, 44)
                canvas.drawCircle(c, c, r, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2.6f
                paint.color = ColorUtils.setAlphaComponent(color, 165)
                canvas.drawCircle(c, c, r, paint)
                paint.style = Paint.Style.FILL
                paint.color = Color.argb(215, 255, 255, 255)
                canvas.drawCircle(c - r * 0.34f, c - r * 0.36f, r * 0.24f, paint)
            }
            ThemeParticleKind.PETALS -> {
                paint.shader = LinearGradient(
                    c - r, c, c + r, c,
                    Color.argb(235, 255, 78, 114),
                    Color.argb(210, 172, 0, 40),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawOval(c - r, c - r * 0.56f, c + r, c + r * 0.56f, paint)
            }
            ThemeParticleKind.MIST -> {
                paint.shader = RadialGradient(
                    c, c, r,
                    intArrayOf(ColorUtils.setAlphaComponent(color, 130), Color.TRANSPARENT),
                    null, Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(c, c, r, paint)
            }
            ThemeParticleKind.NONE -> return null
        }
        sprites[key] = bmp
        return bmp
    }

    private fun stackBlur(sent: Bitmap, radius: Int): Bitmap {
        val bitmap = sent.copy(Bitmap.Config.ARGB_8888, true)
        val w = bitmap.width
        val h = bitmap.height
        val pix = IntArray(w * h)
        bitmap.getPixels(pix, 0, w, 0, 0, w, h)
        val wm = w - 1; val hm = h - 1; val wh = w * h
        val div = radius + radius + 1
        val r = IntArray(wh); val g = IntArray(wh); val b = IntArray(wh)
        val vmin = IntArray(max(w, h))
        var divsum = (div + 1) shr 1; divsum *= divsum
        val dv = IntArray(256 * divsum)
        for (i in 0 until 256 * divsum) dv[i] = i / divsum
        var yw = 0; var yi = 0
        val stack = Array(div) { IntArray(3) }
        val r1 = radius + 1
        for (y in 0 until h) {
            var rinsum = 0; var ginsum = 0; var binsum = 0
            var routsum = 0; var goutsum = 0; var boutsum = 0
            var rsum = 0; var gsum = 0; var bsum = 0
            for (i in -radius..radius) {
                val p = pix[yi + min(wm, max(i, 0))]
                val sir = stack[i + radius]
                sir[0] = (p and 0xff0000) shr 16; sir[1] = (p and 0x00ff00) shr 8; sir[2] = p and 0x0000ff
                val rbs = r1 - abs(i)
                rsum += sir[0] * rbs; gsum += sir[1] * rbs; bsum += sir[2] * rbs
                if (i > 0) { rinsum += sir[0]; ginsum += sir[1]; binsum += sir[2] }
                else { routsum += sir[0]; goutsum += sir[1]; boutsum += sir[2] }
            }
            var sp = radius
            for (x in 0 until w) {
                r[yi] = dv[rsum]; g[yi] = dv[gsum]; b[yi] = dv[bsum]
                rsum -= routsum; gsum -= goutsum; bsum -= boutsum
                var sir = stack[(sp - radius + div) % div]
                routsum -= sir[0]; goutsum -= sir[1]; boutsum -= sir[2]
                if (y == 0) vmin[x] = min(x + radius + 1, wm)
                val p = pix[yw + vmin[x]]
                sir[0] = (p and 0xff0000) shr 16; sir[1] = (p and 0x00ff00) shr 8; sir[2] = p and 0x0000ff
                rinsum += sir[0]; ginsum += sir[1]; binsum += sir[2]
                rsum += rinsum; gsum += ginsum; bsum += binsum
                sp = (sp + 1) % div
                sir = stack[sp]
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
            yi = x; var sp = radius
            for (y in 0 until h) {
                pix[yi] = (0xff000000.toInt()) or (dv[rsum] shl 16) or (dv[gsum] shl 8) or dv[bsum]
                rsum -= routsum; gsum -= goutsum; bsum -= boutsum
                var sir = stack[(sp - radius + div) % div]
                routsum -= sir[0]; goutsum -= sir[1]; boutsum -= sir[2]
                if (x == 0) vmin[y] = min(y + r1, hm) * w
                val p = x + vmin[y]
                sir[0] = r[p]; sir[1] = g[p]; sir[2] = b[p]
                rinsum += sir[0]; ginsum += sir[1]; binsum += sir[2]
                rsum += rinsum; gsum += ginsum; bsum += binsum
                sp = (sp + 1) % div
                sir = stack[sp]
                routsum += sir[0]; goutsum += sir[1]; boutsum += sir[2]
                rinsum -= sir[0]; ginsum -= sir[1]; binsum -= sir[2]
                yi += w
            }
        }
        bitmap.setPixels(pix, 0, w, 0, 0, w, h)
        return bitmap
    }
}

internal class ThemeEyePulse {
    private var smoothLevel = 0f
    private var smoothBass = 0f
    private var smoothBeat = 0f

    fun isElevated(): Boolean = smoothLevel > 0.01f || smoothBass > 0.01f || smoothBeat > 0.01f

    fun reset() {
        smoothLevel = 0f
        smoothBass = 0f
        smoothBeat = 0f
    }

    fun step(dtSec: Float, playing: Boolean, sample: ReactiveAudioSample): Float {
        val dt = dtSec.coerceIn(0.001f, 0.05f)
        if (playing && sample.live) {
            val lRate = if (sample.level > smoothLevel) 34f else 8.5f
            val bRate = if (sample.bass > smoothBass) 34f else 8.5f
            val kRate = if (sample.beat > smoothBeat) 42f else 9.0f
            smoothLevel += (sample.level - smoothLevel) * (1f - exp(-dt * lRate))
            smoothBass += (sample.bass - smoothBass) * (1f - exp(-dt * bRate))
            smoothBeat += (sample.beat - smoothBeat) * (1f - exp(-dt * kRate))
            return (0.08f + smoothLevel * 0.38f + smoothBass * 0.24f + smoothBeat * 0.68f).coerceIn(0.08f, 1.0f)
        }
        val decay = 1f - exp(-dt * 6.0f)
        smoothLevel *= (1f - decay)
        smoothBass *= (1f - decay)
        smoothBeat *= (1f - decay)
        return (0.14f + smoothLevel * 0.38f + smoothBass * 0.24f + smoothBeat * 0.68f).coerceIn(0.14f, 1.0f)
    }
}

@SuppressLint("ViewConstructor")
@OptIn(UnstableApi::class)
internal class ThemeBackdropView(
    context: Context,
    private val playbackMotion: PlaybackMotion? = null,
) : FrameLayout(context), Choreographer.FrameCallback {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val eyePulse = ThemeEyePulse()
    private var loadJob: Job? = null
    private var resolved: ResolvedPageTheme? = null
    private var active = true
    private var playing = false
    private var extraDim = 0f
    private var dimAnimator: ValueAnimator? = null
    private var displayX = 0f
    private var displayY = 0f
    private var scrollOffsetPx = 0f
    private var displayScrollPx = 0f
    private var particleTimeSec = 0.0
    private var lastFrameNanos = 0L
    private var lastParticleDrawMs = 0L
    private var frameScheduled = false
    private var delayedFrameScheduled = false
    private var sensorRetained = false
    private var meterRegistered = false
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val delayedFrameRunnable = Runnable {
        delayedFrameScheduled = false
        scheduleNextFrame()
    }
    private var lastSkin: TuneSkin? = null
    private var lastVideoBlurRadius = -1
    private val motionWakeCallback: () -> Unit = {
        val theme = resolved
        if (active && isAttachedToWindow && theme != null && theme.active &&
            theme.config.parallax > 0.01f && (playbackMotion?.enabled != false)
        ) {
            scheduleNextFrame()
        }
    }

    private var loadedKey = ""
    private var lastColorFilterKey = ""
    private var videoPlayer: ExoPlayer? = null
    private var videoFilePath: String? = null
    private var videoWidth = 0
    private var videoHeight = 0
    private var videoFrameReady = false

    // Layer 0 (GPU hardware layer): Background artwork + optional live video
    private val bgContainer = FrameLayout(context).apply {
        setLayerType(View.LAYER_TYPE_NONE, null)
    }
    private val bgImageView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
    }
    private val videoTexture = TextureView(context).apply {
        visibility = View.GONE
        alpha = 0f
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyVideoCrop() }
    }

    // Layer 1 (GPU hardware layer): Foreground cutout + aligned eyes glow
    private val fgContainer = FrameLayout(context)
    private val fgImageView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
    }
    private val eyesImageView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        visibility = View.GONE
    }

    // Layer 2 (static GPU layers): Radial vignette + dim tint
    private val vignetteView = View(context)
    private val dimView = View(context)

    // Layer 3: Zero-allocation sprite particle pass
    private val particlesView = object : View(context) {
        private val spritePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        private val matrix = Matrix()
        var sprite: Bitmap? = null
        var count = 0
        var kind = ThemeParticleKind.NONE
        var parallax = 0.8f
        var tiltX = 0f
        var tiltY = 0f
        var scrollPx = 0f
        var timeSec = 0.0

        override fun onDraw(canvas: Canvas) {
            val bmp = sprite ?: return
            if (count <= 0 || kind == ThemeParticleKind.NONE) return
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val sec = timeSec
            val side = min(w, h)
            val shiftBase = side * 0.095f * parallax
            val halfW = bmp.width * 0.5f
            val halfH = bmp.height * 0.5f

            for (i in 0 until count) {
                val n = i.toFloat()
                val farPlane = (i and 1) == 0
                val depth = if (farPlane) 0.78f + hash(n + 19f) * 0.28f else 1.25f + hash(n + 23f) * 0.45f
                val depthAlpha = if (farPlane) 0.55f else 0.90f
                val px = tiltX * shiftBase * depth
                val py = tiltY * shiftBase * depth - (scrollPx * 0.08f * depth * parallax).coerceIn(-h * 0.12f, h * 0.12f)
                val period = when (kind) {
                    ThemeParticleKind.BUBBLES -> 14.0 + hash(n) * 14.0
                    ThemeParticleKind.PETALS -> 10.0 + hash(n) * 11.0
                    ThemeParticleKind.MIST -> 18.0 + hash(n) * 16.0
                    ThemeParticleKind.NONE -> 16.0
                }
                val phase = fracD(sec / period + hash(n + 7f)).toFloat()
                val sway = (hash(n + 3f) * 2f - 1f) * 0.09f * w
                val cx: Float
                val cy: Float
                val rot: Float
                val scale: Float
                when (kind) {
                    ThemeParticleKind.BUBBLES -> {
                        cx = hash(n + 5f) * w + sway * sin(phase * 3.14159f) + px
                        cy = h * 1.08f - phase * 1.18f * h + py
                        rot = 0f
                        scale = (side * 0.00072f) * (0.6f + hash(n + 11f) * 1.1f) * (0.78f + depth * 0.30f)
                    }
                    ThemeParticleKind.PETALS -> {
                        cx = hash(n + 5f) * w + sway * sin(phase * 3.14159f) + px
                        cy = phase * 1.20f * h - 0.08f * h + py
                        rot = phase * 560f + hash(n + 9f) * 360f
                        scale = (side * 0.00068f) * (0.6f + hash(n + 11f) * 1.1f) * (0.78f + depth * 0.30f)
                    }
                    ThemeParticleKind.MIST -> {
                        val drift = fracD(sec / (period * 4.0) + hash(n + 5f)).toFloat()
                        cx = (drift * 1.16f - 0.08f) * w + px
                        cy = hash(n + 13f) * h + sin((sec * (6.2831853 / period) + hash(n + 7f) * 6.2831853)).toFloat() * h * 0.04f + py
                        rot = 0f
                        scale = (side * 0.00080f) * (0.65f + hash(n + 11f) * 1.25f) * (0.8f + depth * 0.25f)
                    }
                    ThemeParticleKind.NONE -> continue
                }
                spritePaint.alpha = (depthAlpha * 255f).roundToInt().coerceIn(0, 255)
                matrix.reset()
                matrix.setTranslate(-halfW, -halfH)
                if (rot != 0f) matrix.postRotate(rot)
                matrix.postScale(scale, scale)
                matrix.postTranslate(cx, cy)
                canvas.drawBitmap(bmp, matrix, spritePaint)
            }
        }

        private fun hash(n: Float): Float = frac(sin(n * 127.1f + 311.7f) * 43758.5453f)
        private fun frac(x: Float): Float = x - floor(x)
        private fun fracD(x: Double): Double = x - floor(x)
    }

    init {
        isClickable = false
        isFocusable = false
        clipChildren = true
        bgContainer.addView(bgImageView, LayoutParams(-1, -1))
        bgContainer.addView(videoTexture, LayoutParams(-1, -1))
        fgContainer.addView(fgImageView, LayoutParams(-1, -1))
        fgContainer.addView(eyesImageView, LayoutParams(-1, -1))
        addView(bgContainer, LayoutParams(-1, -1))
        addView(fgContainer, LayoutParams(-1, -1))
        addView(vignetteView, LayoutParams(-1, -1))
        addView(dimView, LayoutParams(-1, -1))
        addView(particlesView, LayoutParams(-1, -1))
        visibility = View.GONE
    }

    fun bind(theme: ResolvedPageTheme) {
        resolved = theme
        if (!theme.active) {
            lastSkin = theme.skin
            visibility = View.GONE
            stopLoop()
            releaseSensor()
            releaseVideo()
            return
        }
        visibility = View.VISIBLE
        alpha = theme.config.intensity.coerceIn(0f, 1f)
        setBackgroundColor(theme.spec.dimColor)

        applyColorFilter(theme.spec)
        applyVignetteAndDim(theme.spec, theme.config.dim)
        ensureAssets(theme)

        particlesView.visibility = if (theme.config.particles && theme.spec.particleKind != ThemeParticleKind.NONE) View.VISIBLE else View.GONE
        particlesView.kind = theme.spec.particleKind
        particlesView.count = if (theme.config.particles) theme.spec.particleCount else 0
        particlesView.parallax = theme.config.parallax
        particlesView.sprite = ThemeBitmapCache.sprite(theme.spec.particleKind, theme.spec.particleColor)

        val eyesVisible = theme.spec.eyesReactive && theme.config.reactive && !videoFrameReady
        if (!eyesVisible) eyePulse.reset()
        eyesImageView.visibility = if (eyesVisible) View.VISIBLE else View.GONE
        if (theme.spec.hasLiveVideo && theme.config.liveVideo && active && !ThemeStore.isAquariumVideoReady(context)) {
            if (ThemeStore.aquariumVideoStatus.value is ThemeVideoStatus.Idle) {
                ThemeStore.ensureAquariumVideo(context)
            }
        }
        syncVideo(theme)
        applyBlur(theme.config.blur)
        applyTransforms()
        syncLifecycle()
    }

    fun setExtraDim(dim: Float, animate: Boolean = true) {
        val target = dim.coerceIn(0f, 0.7f)
        if (abs(extraDim - target) < 0.002f) return
        dimAnimator?.cancel()
        val baseDim = resolved?.config?.dim ?: 0f
        if (!animate || !ValueAnimator.areAnimatorsEnabled() || !isAttachedToWindow) {
            extraDim = target
            dimView.alpha = (baseDim + extraDim).coerceIn(0f, 0.94f)
            return
        }
        val start = extraDim
        dimAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = 260
            addUpdateListener {
                extraDim = it.animatedValue as Float
                dimView.alpha = (baseDim + extraDim).coerceIn(0f, 0.94f)
            }
            start()
        }
    }

    fun setScrollOffset(px: Float) {
        if (abs(scrollOffsetPx - px) < 0.5f) return
        scrollOffsetPx = px
        if (resolved?.active == true) {
            scheduleNextFrame()
        }
    }

    fun setPlaying(isPlaying: Boolean) {
        if (playing == isPlaying) return
        playing = isPlaying
        syncLifecycle()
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
        releaseSensor()
        releaseMeter()
        releaseVideo()
        eyePulse.reset()
        scope.cancel()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncLifecycle()
        resolved?.let { syncVideo(it) }
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        releaseSensor()
        releaseMeter()
        videoPlayer?.pause()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyTransforms()
        applyVideoCrop()
    }

    override fun doFrame(frameTimeNanos: Long) {
        frameScheduled = false
        val theme = resolved ?: return
        val lowPower = powerManager?.isPowerSaveMode == true
        if (!active || !isAttachedToWindow || !theme.active || lowPower || (playbackMotion?.enabled == false)) return

        val dt = if (lastFrameNanos == 0L) 0.016f else ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
        lastFrameNanos = frameTimeNanos

        val parallaxActive = theme.config.parallax > 0.01f
        val targetX = ThemeParallaxMotion.targetX
        val targetY = ThemeParallaxMotion.targetY
        val tiltDelta = abs(targetX - displayX) + abs(targetY - displayY)
        val scrollDelta = abs(scrollOffsetPx - displayScrollPx)
        val needTiltFrame = parallaxActive && tiltDelta > 0.003f
        val needScrollFrame = parallaxActive && scrollDelta > 0.5f
        val needMotionFrame = needTiltFrame || needScrollFrame
        if (needTiltFrame) {
            val k = 1f - exp(-dt * 12f)
            displayX += (targetX - displayX) * k
            displayY += (targetY - displayY) * k
        } else if (parallaxActive && (displayX != targetX || displayY != targetY)) {
            displayX = targetX
            displayY = targetY
        }
        if (needScrollFrame) {
            val sk = 1f - exp(-dt * 14f)
            displayScrollPx += (scrollOffsetPx - displayScrollPx) * sk
        } else if (parallaxActive && displayScrollPx != scrollOffsetPx) {
            displayScrollPx = scrollOffsetPx
        }
        if (needMotionFrame || (parallaxActive && (displayX != targetX || displayY != targetY))) {
            applyTransforms()
        }

        val needParticles = theme.config.particles && theme.spec.particleKind != ThemeParticleKind.NONE
        if (needParticles) {
            particleTimeSec += dt.toDouble()
            particlesView.timeSec = particleTimeSec
            val nowMs = SystemClock.uptimeMillis()
            if (tiltDelta > 0.01f || scrollDelta > 0.5f || nowMs - lastParticleDrawMs >= 32L) {
                lastParticleDrawMs = nowMs
                particlesView.tiltX = displayX
                particlesView.tiltY = displayY
                particlesView.scrollPx = displayScrollPx
                particlesView.invalidate()
            }
        }

        val eyesActive = theme.spec.eyesReactive && theme.config.reactive
        val needEyes = eyesActive && (playing || eyePulse.isElevated())
        if (needEyes) {
            val sample = if (playing) AudioMeter.reactiveSnapshot() else ReactiveAudioSample(0f, 0f, 0f, false)
            eyesImageView.alpha = eyePulse.step(dt, playing, sample)
        }

        if (needMotionFrame || needEyes) {
            scheduleNextFrame()
        } else if (needParticles) {
            scheduleDelayedFrame(33L)
        } else {
            lastFrameNanos = 0L
        }
    }

    private fun applyTransforms() {
        val theme = resolved ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val p = theme.config.parallax
        val maxShift = min(w, h) * 0.048f * p
        val scrollShift = (displayScrollPx * 0.05f * p).coerceIn(-h * 0.06f, h * 0.06f)
        particlesView.scrollPx = displayScrollPx

        // Opposite-sign parallax between background (-0.65x) and foreground cutout (+0.85x) for genuine 3D depth on the artwork.
        val bgScale = 1f + 0.14f * p
        bgContainer.scaleX = bgScale
        bgContainer.scaleY = bgScale
        bgContainer.translationX = -displayX * maxShift * 0.65f
        bgContainer.translationY = -displayY * maxShift * 0.65f - scrollShift * 0.45f

        val fgScale = 1f + 0.12f * p
        fgContainer.scaleX = fgScale
        fgContainer.scaleY = fgScale
        fgContainer.translationX = displayX * maxShift * 0.85f
        fgContainer.translationY = displayY * maxShift * 0.85f - scrollShift * 0.85f
    }

    private fun applyColorFilter(spec: SkinSpec) {
        val key = "${spec.saturation}:${spec.contrast}"
        if (key == lastColorFilterKey) return
        lastColorFilterKey = key
        val sat = ColorMatrix().apply { setSaturation(spec.saturation) }
        val c = spec.contrast
        val t = 128f * (1f - c)
        sat.postConcat(
            ColorMatrix(
                floatArrayOf(
                    c, 0f, 0f, 0f, t,
                    0f, c, 0f, 0f, t,
                    0f, 0f, c, 0f, t,
                    0f, 0f, 0f, 1f, 0f,
                )
            )
        )
        val filter = ColorMatrixColorFilter(sat)
        bgImageView.colorFilter = filter
        fgImageView.colorFilter = filter
    }

    private fun applyBlur(blur: Float) {
        if (Build.VERSION.SDK_INT >= 31) {
            if (videoTexture.visibility != View.VISIBLE) {
                if (lastVideoBlurRadius != 0) {
                    videoTexture.setRenderEffect(null)
                    lastVideoBlurRadius = 0
                }
                return
            }
            val radiusPx = (blur * 34f * resources.displayMetrics.density).coerceAtLeast(0f).roundToInt()
            if (radiusPx == lastVideoBlurRadius) return
            lastVideoBlurRadius = radiusPx
            videoTexture.setRenderEffect(null)
            if (radiusPx >= 1) {
                videoTexture.setRenderEffect(
                    RenderEffect.createBlurEffect(radiusPx.toFloat(), radiusPx.toFloat(), Shader.TileMode.CLAMP)
                )
            }
            videoTexture.invalidate()
        }
    }

    private fun applyVignetteAndDim(spec: SkinSpec, baseDim: Float) {
        if (spec.vignetteEdge > 0f) {
            vignetteView.visibility = View.VISIBLE
            vignetteView.background = GradientDrawable().apply {
                gradientType = GradientDrawable.RADIAL_GRADIENT
                setGradientCenter(spec.vignetteCenterX, spec.vignetteCenterY)
                gradientRadius = resources.displayMetrics.heightPixels * 0.72f
                colors = intArrayOf(
                    Color.TRANSPARENT,
                    ColorUtils.setAlphaComponent(spec.dimColor, (spec.vignetteEdge * 210f).roundToInt().coerceIn(0, 225)),
                )
            }
        } else {
            vignetteView.visibility = View.GONE
        }
        dimView.setBackgroundColor(spec.dimColor)
        dimView.alpha = (baseDim + extraDim).coerceIn(0f, 0.94f)
    }

    private fun ensureAssets(theme: ResolvedPageTheme) {
        val spec = theme.spec
        val blurBucket = (theme.config.blur * 12f).roundToInt().coerceIn(0, 12)
        val fgBucket = (blurBucket * 0.55f).roundToInt().coerceIn(0, 12)
        val skinChanged = lastSkin != theme.skin
        if (skinChanged) {
            lastSkin = theme.skin
            eyesImageView.setImageDrawable(null)
        }
        val key = "${spec.posterRes}:${spec.foregroundRes}:${spec.eyesMaskRes}:$blurBucket"
        if (key == loadedKey) return
        loadedKey = key
        loadJob?.cancel()

        val cachedBg = ThemeBitmapCache.peek(spec.posterRes, blurBucket)
        val cachedFg = ThemeBitmapCache.peek(spec.foregroundRes, fgBucket)
        val cachedEyes = if (spec.eyesReactive && spec.eyesMaskRes != 0) ThemeBitmapCache.peek(spec.eyesMaskRes, 0) else null
        if (cachedBg != null && (spec.foregroundRes == 0 || cachedFg != null) &&
            (!spec.eyesReactive || spec.eyesMaskRes == 0 || cachedEyes != null)
        ) {
            bgImageView.setImageBitmap(cachedBg)
            fgImageView.setImageBitmap(cachedFg)
            eyesImageView.setImageBitmap(cachedEyes)
            if (cachedEyes != null) eyesImageView.colorFilter = null
            return
        }
        if (skinChanged) {
            val fastBg = ThemeBitmapCache.peek(spec.posterRes, 0)
            val fastFg = ThemeBitmapCache.peek(spec.foregroundRes, 0)
            if (fastBg != null) bgImageView.setImageBitmap(fastBg) else bgImageView.setImageDrawable(null)
            if (fastFg != null) fgImageView.setImageBitmap(fastFg) else fgImageView.setImageDrawable(null)
        }
        loadJob = scope.launch {
            val bg = withContext(Dispatchers.IO) {
                if (blurBucket > 0) ThemeBitmapCache.decodeBlurred(context, spec.posterRes, blurBucket)
                else ThemeBitmapCache.decode(context, spec.posterRes)
            }
            val fg = withContext(Dispatchers.IO) {
                if (fgBucket > 0) ThemeBitmapCache.decodeBlurred(context, spec.foregroundRes, fgBucket)
                else ThemeBitmapCache.decode(context, spec.foregroundRes)
            }
            val eyes = withContext(Dispatchers.IO) {
                if (spec.eyesReactive && spec.eyesMaskRes != 0) ThemeBitmapCache.decode(context, spec.eyesMaskRes) else null
            }
            if (loadedKey == key) {
                bgImageView.setImageBitmap(bg)
                fgImageView.setImageBitmap(fg)
                eyesImageView.setImageBitmap(eyes)
                if (eyes != null) {
                    eyesImageView.colorFilter = null
                }
            }
        }
    }

    private fun syncVideo(theme: ResolvedPageTheme) {
        val lowPower = powerManager?.isPowerSaveMode == true
        val wantVideo = theme.active &&
            theme.spec.hasLiveVideo &&
            theme.config.liveVideo &&
            active &&
            isAttachedToWindow &&
            !lowPower &&
            (playbackMotion?.enabled != false) &&
            ThemeStore.isAquariumVideoReady(context)
        if (!wantVideo) {
            videoPlayer?.pause()
            releaseVideo()
            return
        }
        val file = ThemeStore.aquariumVideoFile(context)
        if (videoPlayer == null || videoFilePath != file.absolutePath) {
            releaseVideo()
            videoFilePath = file.absolutePath
            videoFrameReady = false
            videoTexture.alpha = 0f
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

                override fun onRenderedFirstFrame() {
                    val current = resolved
                    if (current == null || !current.active || !current.spec.hasLiveVideo || !current.config.liveVideo) return
                    videoFrameReady = true
                    applyVideoCrop()
                    applyBlur(current.config.blur)
                    videoTexture.animate().alpha(1f).setDuration(160L).start()
                    fgContainer.visibility = View.GONE
                }
            })
            exo.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(file)))
            exo.prepare()
            exo.playWhenReady = true
            videoPlayer = exo
        } else {
            videoTexture.visibility = View.VISIBLE
            applyVideoCrop()
            applyBlur(theme.config.blur)
            if (videoFrameReady) {
                videoTexture.alpha = 1f
                fgContainer.visibility = View.GONE
            }
            videoPlayer?.playWhenReady = true
        }
    }

    private fun applyVideoCrop() {
        val theme = resolved ?: return
        if (videoTexture.visibility != View.VISIBLE) return
        val vw = videoTexture.width.toFloat()
        val vh = videoTexture.height.toFloat()
        if (vw <= 0f || vh <= 0f || videoWidth <= 0 || videoHeight <= 0) return
        val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()
        val viewAspect = vw / vh
        var sx = 1f
        var sy = 1f
        var tx = 0f
        if (videoAspect > viewAspect) {
            sx = videoAspect / viewAspect
            val fullW = vw * sx
            val extra = fullW - vw
            tx = extra * (0.5f - theme.spec.videoFocusX)
        } else {
            sy = viewAspect / videoAspect
        }
        val matrix = Matrix().apply {
            setScale(sx, sy, vw / 2f, vh / 2f)
            postTranslate(tx, 0f)
        }
        videoTexture.setTransform(matrix)
    }

    private fun releaseVideo() {
        videoFrameReady = false
        videoPlayer?.setVideoTextureView(null)
        videoPlayer?.release()
        videoPlayer = null
        videoFilePath = null
        if (Build.VERSION.SDK_INT >= 31 && lastVideoBlurRadius != 0) {
            videoTexture.setRenderEffect(null)
            lastVideoBlurRadius = 0
        }
        videoTexture.alpha = 0f
        videoTexture.visibility = View.GONE
        fgContainer.visibility = View.VISIBLE
    }

    private fun syncLifecycle() {
        val theme = resolved
        val lowPower = powerManager?.isPowerSaveMode == true
        val wantActive = theme != null && theme.active && active && isAttachedToWindow && !lowPower && (playbackMotion?.enabled != false)
        if (wantActive && theme!!.config.parallax > 0.01f) {
            if (!sensorRetained) {
                sensorRetained = true
                ThemeParallaxMotion.retain(context, motionWakeCallback)
            }
        } else {
            releaseSensor()
        }
        val wantMeter = wantActive && theme!!.spec.eyesReactive && theme.config.reactive && playing
        if (wantMeter && !meterRegistered) {
            meterRegistered = true
            AudioMeter.addConsumer()
        } else if (!wantMeter) {
            releaseMeter()
        }
        val needLoop = wantActive && (
            theme!!.config.parallax > 0.01f ||
                (theme.config.particles && theme.spec.particleKind != ThemeParticleKind.NONE) ||
                (theme.spec.eyesReactive && theme.config.reactive && (playing || eyePulse.isElevated()))
            )
        if (needLoop) {
            scheduleNextFrame()
        } else {
            stopLoop()
        }
    }

    private fun scheduleNextFrame() {
        if (delayedFrameScheduled) {
            removeCallbacks(delayedFrameRunnable)
            delayedFrameScheduled = false
        }
        if (!frameScheduled) {
            frameScheduled = true
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun scheduleDelayedFrame(delayMs: Long) {
        if (!frameScheduled && !delayedFrameScheduled) {
            delayedFrameScheduled = true
            postOnAnimationDelayed(delayedFrameRunnable, delayMs)
        }
    }

    private fun stopLoop() {
        if (delayedFrameScheduled) {
            removeCallbacks(delayedFrameRunnable)
            delayedFrameScheduled = false
        }
        if (frameScheduled) {
            frameScheduled = false
            Choreographer.getInstance().removeFrameCallback(this)
        }
        lastFrameNanos = 0L
    }

    private fun releaseSensor() {
        if (sensorRetained) {
            sensorRetained = false
            ThemeParallaxMotion.release(motionWakeCallback)
        }
    }

    private fun releaseMeter() {
        if (meterRegistered) {
            meterRegistered = false
            AudioMeter.removeConsumer()
        }
    }
}
