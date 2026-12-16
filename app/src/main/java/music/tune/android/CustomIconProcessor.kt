package music.tune.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import androidx.core.graphics.ColorUtils
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal enum class CustomIconStyle(val id: String, val title: String) {
    SMART("smart", "Умная"),
    CUTOUT("cutout", "Вырезка"),
    GLOSS("gloss", "Стекло"),
    EMBLEM("emblem", "Эмблема"),
}

internal enum class CustomIconBackdrop(val id: String, val title: String) {
    AUTO("auto", "Авто"),
    DARK("dark", "Тёмный"),
    LIGHT("light", "Светлый"),
    TUNE("tune", "Tune"),
}

internal data class CustomIconOptions(
    val style: CustomIconStyle = CustomIconStyle.SMART,
    val backdrop: CustomIconBackdrop = CustomIconBackdrop.AUTO,
    val enhance: Boolean = true,
    val contentScale: Float = 0.84f,
)

internal data class IconPalette(
    val primary: Int,
    val secondary: Int,
    val accent: Int,
    val isLightImage: Boolean,
)

internal object CustomIconMath {
    fun clampScale(value: Float): Float = value.coerceIn(0.62f, 1.0f)

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xff shl 24) or ((r.coerceIn(0, 255)) shl 16) or ((g.coerceIn(0, 255)) shl 8) or b.coerceIn(0, 255)

    private fun rgbToHsl(color: Int, out: FloatArray) {
        val rf = ((color ushr 16) and 0xff) / 255f
        val gf = ((color ushr 8) and 0xff) / 255f
        val bf = (color and 0xff) / 255f
        val max = max(rf, max(gf, bf))
        val min = min(rf, min(gf, bf))
        val delta = max - min
        val l = (max + min) * 0.5f
        val s: Float
        val h: Float
        if (delta == 0f) {
            h = 0f
            s = 0f
        } else {
            s = delta / (1f - abs(2f * l - 1f))
            h = when (max) {
                rf -> ((gf - bf) / delta) % 6f
                gf -> (bf - rf) / delta + 2f
                else -> (rf - gf) / delta + 4f
            } * 60f
        }
        out[0] = (h + 360f) % 360f
        out[1] = s.coerceIn(0f, 1f)
        out[2] = l.coerceIn(0f, 1f)
    }

    private fun hslToRgb(hsl: FloatArray): Int {
        val h = hsl[0]
        val s = hsl[1]
        val l = hsl[2]
        val c = (1f - abs(2f * l - 1f)) * s
        val x = c * (1f - abs((h / 60f) % 2f - 1f))
        val m = l - c * 0.5f
        val (rf, gf, bf) = when {
            h < 60f -> Triple(c, x, 0f)
            h < 120f -> Triple(x, c, 0f)
            h < 180f -> Triple(0f, c, x)
            h < 240f -> Triple(0f, x, c)
            h < 300f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        return argb(
            ((rf + m) * 255f).roundToInt(),
            ((gf + m) * 255f).roundToInt(),
            ((bf + m) * 255f).roundToInt(),
        )
    }

    fun quantizePalette(argbPixels: IntArray): IconPalette {
        if (argbPixels.isEmpty()) {
            return IconPalette(0xff1e1e24.toInt(), 0xff101014.toInt(), 0xfffacc15.toInt(), false)
        }
        val buckets = HashMap<Int, Long>()
        var sumLum = 0.0
        var count = 0
        for (px in argbPixels) {
            if (((px ushr 24) and 0xff) < 40) continue
            val r = (px ushr 16) and 0xff
            val g = (px ushr 8) and 0xff
            val b = px and 0xff
            sumLum += 0.299 * r + 0.587 * g + 0.114 * b
            count++
            val key = ((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4)
            buckets[key] = (buckets[key] ?: 0L) + 1L
        }
        if (count == 0) {
            return IconPalette(0xff1e1e24.toInt(), 0xff101014.toInt(), 0xfffacc15.toInt(), false)
        }
        val avgLum = sumLum / count
        val ranked = buckets.entries.sortedByDescending { it.value }.map { (key, _) ->
            val r = ((key shr 8) and 0xf) * 16 + 8
            val g = ((key shr 4) and 0xf) * 16 + 8
            val b = (key and 0xf) * 16 + 8
            argb(r, g, b)
        }
        val hsl = FloatArray(3)
        val vibrant = ranked.firstOrNull { c ->
            rgbToHsl(c, hsl)
            hsl[1] >= 0.25f && hsl[2] in 0.18f..0.82f
        } ?: ranked.first()
        rgbToHsl(vibrant, hsl)
        val primaryHsl = floatArrayOf(hsl[0], (hsl[1] * 0.85f).coerceIn(0.15f, 0.72f), (hsl[2] * 0.55f).coerceIn(0.14f, 0.34f))
        val secondaryHsl = floatArrayOf((hsl[0] + 18f) % 360f, (hsl[1] * 0.9f).coerceIn(0.12f, 0.65f), (primaryHsl[2] * 0.58f).coerceIn(0.06f, 0.22f))
        val accentHsl = floatArrayOf(hsl[0], max(hsl[1], 0.55f).coerceAtMost(0.92f), hsl[2].coerceIn(0.48f, 0.68f))
        return IconPalette(
            primary = hslToRgb(primaryHsl),
            secondary = hslToRgb(secondaryHsl),
            accent = hslToRgb(accentHsl),
            isLightImage = avgLum > 165.0,
        )
    }

    fun clampCropCenter(center: Float, halfVisible: Float): Float {
        if (halfVisible >= 0.5f) return 0.5f
        return center.coerceIn(halfVisible, 1f - halfVisible)
    }
}

internal object CustomIconProcessor {
    fun renderSquare(
        source: Bitmap,
        options: CustomIconOptions,
        sizePx: Int = 512,
    ): Bitmap = renderInternal(source, options, sizePx, adaptiveSafeMargin = false)

    fun renderAdaptive(
        source: Bitmap,
        options: CustomIconOptions,
        sizePx: Int = 432,
    ): Bitmap = renderInternal(source, options, sizePx, adaptiveSafeMargin = true)

    private fun renderInternal(
        source: Bitmap,
        options: CustomIconOptions,
        sizePx: Int,
        adaptiveSafeMargin: Boolean,
    ): Bitmap {
        val safeSide = sizePx.coerceIn(64, 1024)
        val working = Bitmap.createScaledBitmap(source, safeSide, safeSide, true)
        val enhanced = if (options.enhance) enhanceForIcon(working) else working
        if (enhanced !== working) working.recycle()

        val palette = extractPalette(enhanced)
        val out = Bitmap.createBitmap(safeSide, safeSide, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val scale = CustomIconMath.clampScale(options.contentScale)
        val adaptiveFactor = if (adaptiveSafeMargin) 0.68f else 1.0f

        when (options.style) {
            CustomIconStyle.SMART -> {
                val border = analyzeBorderUniformity(enhanced)
                if (border.isUniform) {
                    drawBackdrop(canvas, safeSide, options.backdrop, palette)
                    val subject = extractBorderMatte(enhanced, border.color)
                    val contentScale = (scale * 0.88f * adaptiveFactor).coerceIn(0.45f, 0.94f)
                    drawFramedSubject(canvas, subject, safeSide, contentScale, dropShadow = true, medallionIfFull = false)
                    if (subject !== enhanced) subject.recycle()
                } else {
                    drawBackdrop(canvas, safeSide, options.backdrop, palette)
                    if (adaptiveSafeMargin) {
                        val contentScale = (scale * 0.86f * adaptiveFactor).coerceIn(0.48f, 0.78f)
                        drawFramedSubject(canvas, enhanced, safeSide, contentScale, dropShadow = true, medallionIfFull = true)
                    } else {
                        drawFullBleedArtwork(canvas, enhanced, safeSide, scale, glossOverlay = false)
                    }
                }
            }
            CustomIconStyle.CUTOUT -> {
                drawBackdrop(canvas, safeSide, options.backdrop, palette)
                val border = analyzeBorderUniformity(enhanced)
                val subject = extractBorderMatte(enhanced, border.color)
                val coverage = transparentCoverage(subject)
                val useMedallion = coverage < 0.08f || coverage > 0.94f
                val contentScale = (scale * 0.88f * adaptiveFactor).coerceIn(0.45f, 0.92f)
                drawFramedSubject(
                    canvas,
                    if (useMedallion) enhanced else subject,
                    safeSide,
                    contentScale,
                    dropShadow = true,
                    medallionIfFull = useMedallion,
                )
                if (subject !== enhanced) subject.recycle()
            }
            CustomIconStyle.GLOSS -> {
                drawBackdrop(canvas, safeSide, options.backdrop, palette)
                if (adaptiveSafeMargin) {
                    val contentScale = (scale * 0.86f * adaptiveFactor).coerceIn(0.48f, 0.78f)
                    drawFramedSubject(canvas, enhanced, safeSide, contentScale, dropShadow = true, medallionIfFull = true)
                    drawGlossHighlight(canvas, safeSide)
                } else {
                    drawFullBleedArtwork(canvas, enhanced, safeSide, scale, glossOverlay = true)
                }
            }
            CustomIconStyle.EMBLEM -> {
                val emblemBackdrop = if (options.backdrop == CustomIconBackdrop.AUTO) {
                    if (palette.isLightImage) CustomIconBackdrop.LIGHT else CustomIconBackdrop.DARK
                } else options.backdrop
                drawBackdrop(canvas, safeSide, emblemBackdrop, palette)
                val duotone = buildEmblemBitmap(enhanced, emblemBackdrop, palette)
                val contentScale = (scale * 0.82f * adaptiveFactor).coerceIn(0.45f, 0.86f)
                drawFramedSubject(canvas, duotone, safeSide, contentScale, dropShadow = true, medallionIfFull = true)
                duotone.recycle()
                drawEmblemFrame(canvas, safeSide, adaptiveSafeMargin, emblemBackdrop, palette)
            }
        }

        enhanced.recycle()
        return out
    }

    private fun extractPalette(bitmap: Bitmap): IconPalette {
        val sample = Bitmap.createScaledBitmap(bitmap, 32, 32, true)
        val pixels = IntArray(32 * 32)
        sample.getPixels(pixels, 0, 32, 0, 0, 32, 32)
        sample.recycle()
        return CustomIconMath.quantizePalette(pixels)
    }

    private fun enhanceForIcon(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val colorAdjusted = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(colorAdjusted)
        val sat = ColorMatrix().apply { setSaturation(1.16f) }
        val contrast = 1.07f
        val translate = (-0.5f * contrast + 0.5f) * 255f + 3f
        val cm = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, translate,
                0f, contrast, 0f, 0f, translate,
                0f, 0f, contrast, 0f, translate,
                0f, 0f, 0f, 1f, 0f,
            )
        )
        cm.preConcat(sat)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(cm)
        }
        c.drawBitmap(src, 0f, 0f, paint)
        return unsharpMask(colorAdjusted, amount = 0.40f).also {
            if (it !== colorAdjusted) colorAdjusted.recycle()
        }
    }

    private fun unsharpMask(src: Bitmap, amount: Float): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = pixels.copyOf()
        for (y in 1 until h - 1) {
            val row = y * w
            val prev = (y - 1) * w
            val next = (y + 1) * w
            for (x in 1 until w - 1) {
                val idx = row + x
                val c0 = pixels[idx]
                val a = Color.alpha(c0)
                if (a == 0) continue
                val c1 = pixels[prev + x]
                val c2 = pixels[next + x]
                val c3 = pixels[row + x - 1]
                val c4 = pixels[row + x + 1]
                val blurR = (Color.red(c1) + Color.red(c2) + Color.red(c3) + Color.red(c4)) shr 2
                val blurG = (Color.green(c1) + Color.green(c2) + Color.green(c3) + Color.green(c4)) shr 2
                val blurB = (Color.blue(c1) + Color.blue(c2) + Color.blue(c3) + Color.blue(c4)) shr 2
                val r = (Color.red(c0) + amount * (Color.red(c0) - blurR)).roundToInt().coerceIn(0, 255)
                val g = (Color.green(c0) + amount * (Color.green(c0) - blurG)).roundToInt().coerceIn(0, 255)
                val b = (Color.blue(c0) + amount * (Color.blue(c0) - blurB)).roundToInt().coerceIn(0, 255)
                out[idx] = Color.argb(a, r, g, b)
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(out, 0, w, 0, 0, w, h)
        }
    }

    private fun drawBackdrop(canvas: Canvas, side: Int, mode: CustomIconBackdrop, palette: IconPalette) {
        val top: Int
        val bottom: Int
        val glow: Int
        when (mode) {
            CustomIconBackdrop.DARK -> {
                top = 0xff16161b.toInt()
                bottom = 0xff09090c.toInt()
                glow = ColorUtils.setAlphaComponent(palette.accent, 52)
            }
            CustomIconBackdrop.LIGHT -> {
                top = 0xfff8fafc.toInt()
                bottom = 0xffe2e8f0.toInt()
                glow = ColorUtils.setAlphaComponent(palette.accent, 44)
            }
            CustomIconBackdrop.TUNE -> {
                top = 0xff22201b.toInt()
                bottom = 0xff0f0f12.toInt()
                glow = 0x48facc15
            }
            CustomIconBackdrop.AUTO -> {
                top = palette.primary
                bottom = palette.secondary
                glow = ColorUtils.setAlphaComponent(palette.accent, 68)
            }
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, side * 0.4f, side.toFloat(), top, bottom, Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, 0f, side.toFloat(), side.toFloat(), bgPaint)

        val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                side * 0.5f,
                side * 0.44f,
                side * 0.55f,
                glow,
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, side.toFloat(), side.toFloat(), glowPaint)
    }

    private fun drawFullBleedArtwork(
        canvas: Canvas,
        art: Bitmap,
        side: Int,
        scale: Float,
        glossOverlay: Boolean,
    ) {
        val zoom = 1f + (1f - scale) * 0.35f
        val dstW = side * zoom
        val dx = (side - dstW) * 0.5f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(art, null, RectF(dx, dx, dx + dstW, dx + dstW), paint)

        // Subtle ambient vignette + crisp inner studio rim
        val vignette = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                side * 0.5f,
                side * 0.5f,
                side * 0.76f,
                intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, 0x33000000),
                floatArrayOf(0f, 0.68f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, side.toFloat(), side.toFloat(), vignette)
        if (glossOverlay) drawGlossHighlight(canvas, side)
        val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(2f, side * 0.008f)
            color = 0x26ffffff
        }
        canvas.drawRect(0f, 0f, side.toFloat(), side.toFloat(), rimPaint)
    }

    private fun drawGlossHighlight(canvas: Canvas, side: Int) {
        val path = Path().apply {
            moveTo(0f, 0f)
            lineTo(side.toFloat(), 0f)
            lineTo(side.toFloat(), side * 0.34f)
            quadTo(side * 0.5f, side * 0.48f, 0f, side * 0.34f)
            close()
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, 0f, side * 0.46f, 0x45ffffff, 0x06ffffff, Shader.TileMode.CLAMP)
        }
        canvas.drawPath(path, paint)
    }

    private fun drawFramedSubject(
        canvas: Canvas,
        subject: Bitmap,
        side: Int,
        scale: Float,
        dropShadow: Boolean,
        medallionIfFull: Boolean,
    ) {
        val targetSide = side * scale
        val left = (side - targetSide) * 0.5f
        val top = (side - targetSide) * 0.5f
        val dst = RectF(left, top, left + targetSide, top + targetSide)

        val contentBitmap = if (medallionIfFull) {
            val rounded = Bitmap.createBitmap(subject.width, subject.height, Bitmap.Config.ARGB_8888)
            val rc = Canvas(rounded)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            val radius = subject.width * 0.24f
            rc.drawRoundRect(0f, 0f, subject.width.toFloat(), subject.height.toFloat(), radius, radius, p)
            p.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
            rc.drawBitmap(subject, 0f, 0f, p)
            rounded
        } else subject

        if (dropShadow) {
            val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                alpha = 90
                colorFilter = ColorMatrixColorFilter(
                    ColorMatrix(
                        floatArrayOf(
                            0f, 0f, 0f, 0f, 0f,
                            0f, 0f, 0f, 0f, 0f,
                            0f, 0f, 0f, 0f, 0f,
                            0f, 0f, 0f, 0.55f, 0f,
                        )
                    )
                )
            }
            val dy = side * 0.025f
            canvas.drawBitmap(contentBitmap, null, RectF(left, top + dy, left + targetSide, top + targetSide + dy), shadowPaint)
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(contentBitmap, null, dst, paint)

        if (medallionIfFull) {
            val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = max(2f, side * 0.008f)
                color = 0x33ffffff
            }
            val r = targetSide * 0.24f
            canvas.drawRoundRect(dst, r, r, border)
            if (contentBitmap !== subject) contentBitmap.recycle()
        }
    }

    private fun drawEmblemFrame(
        canvas: Canvas,
        side: Int,
        adaptiveSafeMargin: Boolean,
        backdrop: CustomIconBackdrop,
        palette: IconPalette,
    ) {
        val inset = side * (if (adaptiveSafeMargin) 0.21f else 0.07f)
        val rect = RectF(inset, inset, side - inset, side - inset)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(2f, side * 0.01f)
            color = when (backdrop) {
                CustomIconBackdrop.TUNE -> 0x99facc15.toInt()
                CustomIconBackdrop.LIGHT -> 0x3318181b
                else -> ColorUtils.setAlphaComponent(palette.accent, 110)
            }
        }
        val radius = rect.width() * 0.24f
        canvas.drawRoundRect(rect, radius, radius, paint)
    }

    private fun buildEmblemBitmap(src: Bitmap, backdrop: CustomIconBackdrop, palette: IconPalette): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val ink = when (backdrop) {
            CustomIconBackdrop.LIGHT -> 0xff18181b.toInt()
            CustomIconBackdrop.TUNE -> 0xfffacc15.toInt()
            else -> 0xfffafafa.toInt()
        }
        val mid = when (backdrop) {
            CustomIconBackdrop.LIGHT -> 0xffca8a04.toInt()
            CustomIconBackdrop.TUNE -> 0xffe5a800.toInt()
            else -> palette.accent
        }
        val inkR = Color.red(ink)
        val inkG = Color.green(ink)
        val inkB = Color.blue(ink)
        val midR = Color.red(mid)
        val midG = Color.green(mid)
        val midB = Color.blue(mid)

        val out = IntArray(pixels.size)
        for (i in pixels.indices) {
            val px = pixels[i]
            val alpha = Color.alpha(px)
            if (alpha < 24) {
                out[i] = 0
                continue
            }
            val lum = (0.299f * Color.red(px) + 0.587f * Color.green(px) + 0.114f * Color.blue(px)) / 255f
            val tone = if (backdrop == CustomIconBackdrop.LIGHT) 1f - lum else lum
            val stretched = ((tone - 0.18f) / 0.68f).coerceIn(0f, 1f)
            val r = (midR + (inkR - midR) * stretched).roundToInt().coerceIn(0, 255)
            val g = (midG + (inkG - midG) * stretched).roundToInt().coerceIn(0, 255)
            val b = (midB + (inkB - midB) * stretched).roundToInt().coerceIn(0, 255)
            val finalAlpha = (alpha * (0.25f + 0.75f * stretched)).roundToInt().coerceIn(0, 255)
            out[i] = Color.argb(finalAlpha, r, g, b)
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(out, 0, w, 0, 0, w, h)
        }
    }

    private data class BorderStats(val color: Int, val isUniform: Boolean)

    private fun analyzeBorderUniformity(src: Bitmap): BorderStats {
        val sample = Bitmap.createScaledBitmap(src, 48, 48, true)
        val edge = ArrayList<Int>(48 * 4)
        for (x in 0 until 48) {
            edge.add(sample.getPixel(x, 0))
            edge.add(sample.getPixel(x, 47))
        }
        for (y in 1 until 47) {
            edge.add(sample.getPixel(0, y))
            edge.add(sample.getPixel(47, y))
        }
        sample.recycle()
        val transparentEdges = edge.count { Color.alpha(it) < 40 }
        if (transparentEdges > edge.size * 0.45f) {
            return BorderStats(Color.TRANSPARENT, true)
        }
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        for (c in edge) {
            sumR += Color.red(c)
            sumG += Color.green(c)
            sumB += Color.blue(c)
        }
        val n = edge.size.coerceAtLeast(1)
        val meanR = (sumR / n).toInt()
        val meanG = (sumG / n).toInt()
        val meanB = (sumB / n).toInt()
        var avgDist = 0.0
        for (c in edge) {
            val dr = Color.red(c) - meanR
            val dg = Color.green(c) - meanG
            val db = Color.blue(c) - meanB
            avgDist += sqrt((dr * dr + dg * dg + db * db).toDouble())
        }
        avgDist /= n
        return BorderStats(Color.rgb(meanR, meanG, meanB), avgDist < 34.0)
    }

    private fun extractBorderMatte(src: Bitmap, bgColor: Int): Bitmap {
        val maskSide = 128
        val small = Bitmap.createScaledBitmap(src, maskSide, maskSide, true)
        val pixels = IntArray(maskSide * maskSide)
        small.getPixels(pixels, 0, maskSide, 0, 0, maskSide, maskSide)
        small.recycle()

        val bgR = Color.red(bgColor)
        val bgG = Color.green(bgColor)
        val bgB = Color.blue(bgColor)
        val isBg = BooleanArray(maskSide * maskSide)
        val queue = IntArray(maskSide * maskSide)
        var head = 0
        var tail = 0

        fun matchesBg(idx: Int): Boolean {
            val px = pixels[idx]
            if (Color.alpha(px) < 40) return true
            if (bgColor == Color.TRANSPARENT) return false
            val dr = Color.red(px) - bgR
            val dg = Color.green(px) - bgG
            val db = Color.blue(px) - bgB
            return (dr * dr + dg * dg + db * db) < 48 * 48
        }

        fun seed(x: Int, y: Int) {
            val idx = y * maskSide + x
            if (!isBg[idx] && matchesBg(idx)) {
                isBg[idx] = true
                queue[tail++] = idx
            }
        }

        for (x in 0 until maskSide) {
            seed(x, 0)
            seed(x, maskSide - 1)
        }
        for (y in 1 until maskSide - 1) {
            seed(0, y)
            seed(maskSide - 1, y)
        }

        while (head < tail) {
            val curr = queue[head++]
            val x = curr % maskSide
            val y = curr / maskSide
            if (x > 0) seed(x - 1, y)
            if (x < maskSide - 1) seed(x + 1, y)
            if (y > 0) seed(x, y - 1)
            if (y < maskSide - 1) seed(x, y + 1)
        }

        val alphaMask = Bitmap.createBitmap(maskSide, maskSide, Bitmap.Config.ARGB_8888)
        val maskPixels = IntArray(maskSide * maskSide)
        for (i in maskPixels.indices) {
            maskPixels[i] = if (isBg[i]) 0 else Color.WHITE
        }
        alphaMask.setPixels(maskPixels, 0, maskSide, 0, 0, maskSide, maskSide)
        val scaledMask = Bitmap.createScaledBitmap(alphaMask, src.width, src.height, true)
        alphaMask.recycle()

        val result = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(src, 0f, 0f, p)
        p.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        canvas.drawBitmap(scaledMask, 0f, 0f, p)
        scaledMask.recycle()
        return result
    }

    private fun transparentCoverage(bmp: Bitmap): Float {
        val step = max(1, bmp.width / 32)
        var total = 0
        var opaque = 0
        for (y in 0 until bmp.height step step) {
            for (x in 0 until bmp.width step step) {
                total++
                if (Color.alpha(bmp.getPixel(x, y)) > 128) opaque++
            }
        }
        return if (total == 0) 1f else opaque.toFloat() / total.toFloat()
    }
}
