package com.shidongliang.vinledger

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 车架号铭牌 / 挡风玻璃钢印的文字识别（不依赖条码）。
 *
 * 现场拍法千差万别：字串可能是竖排、倒着、白字黑底、带反光。
 * 所以这里对同一张图做多组「旋转 × 反色」组合，先用校验位挑出正确结果：
 * VIN 第 9 位是校验位，算得上就说明这一串基本没读错。
 */
object VinOcr {

    data class Result(val vin: String?, val rawText: String)

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val VIN_CHARS = "0123456789ABCDEFGHJKLMNPRSTUVWXYZ"
    private val WEIGHTS = intArrayOf(8, 7, 6, 5, 4, 3, 2, 10, 0, 9, 8, 7, 6, 5, 4, 3, 2)

    /** 从文件识别：图片先缩到 2000 长边，够清晰又不至于太慢 */
    fun recognizeFile(file: File, maxSide: Int = 2000): Result {
        val bitmap = runCatching { decode(file, maxSide) }.getOrNull()
            ?: return Result(null, "")
        return try {
            recognize(bitmap)
        } finally {
            runCatching { if (!bitmap.isRecycled) bitmap.recycle() }
        }
    }

    fun recognize(bitmap: Bitmap): Result {
        val base = scaleDown(bitmap, 2000)
        val texts = StringBuilder()
        val extras = ArrayList<Bitmap>(1)
        var best: String? = null
        var bestScore = -1

        try {
            // 先全图；全图读不出来再把中间区域放大一点重试（铭牌通常就在画面中间）
            val regions = arrayListOf(base)
            cropCenter(base, 0.75f, 0.85f)?.let {
                extras.add(it)
                regions.add(it)
            }

            val dark = isDark(base)
            val rotations = intArrayOf(270, 90, 0, 180)

            for (region in regions) {
                for (rot in rotations) {
                    val rotated = if (rot == 0) region else rotate(region, rot)
                    val inverted = invert(rotated)
                    for (tryInvert in if (dark) booleanArrayOf(true, false) else booleanArrayOf(false, true)) {
                        val image = if (tryInvert) inverted else rotated
                        val text = textOf(image)
                        if (!text.isNullOrBlank()) {
                            texts.append(text).append('\n')
                            val vin = extract(text)
                            if (vin != null) {
                                val score = score(vin)
                                if (score > bestScore) {
                                    bestScore = score
                                    best = vin
                                }
                                if (checksumOk(vin)) {
                                    return Result(vin, texts.toString())
                                }
                            }
                        }
                    }
                    if (inverted !== rotated) runCatching { inverted.recycle() }
                    if (rotated !== region) runCatching { rotated.recycle() }
                }
            }
            return Result(best, texts.toString())
        } catch (t: Throwable) {
            return Result(best, texts.toString())
        } finally {
            extras.forEach { runCatching { it.recycle() } }
            if (base !== bitmap) runCatching { base.recycle() }
        }
    }

    /** 识别整段文字（失败返回 null），阻塞调用，必须放在 IO 线程 */
    private fun textOf(bitmap: Bitmap): String? = runCatching {
        val result = Tasks.await(
            recognizer.process(InputImage.fromBitmap(bitmap, 0)),
            5,
            TimeUnit.SECONDS
        )
        result.text.ifBlank { null }
    }.getOrNull()

    // MARK: - 车架号提取与校验

    /**
     * 把 OCR 文本洗成字母数字并滑窗找 17 位车架号。
     * VIN 里不会有 I / O / Q，所以这些字符一定是 1 / 0 / 0 读错了，先纠正再匹配。
     */
    fun extract(text: String): String? {
        val cleaned = buildString {
            for (raw in text.uppercase(Locale.US)) {
                val ch = when (raw) {
                    'I' -> '1'
                    'O' -> '0'
                    'Q' -> '0'
                    else -> raw
                }
                if (ch in VIN_CHARS) append(ch)
            }
        }
        if (cleaned.length < 17) return null

        var best: String? = null
        var bestScore = -1
        for (i in 0..cleaned.length - 17) {
            val window = cleaned.substring(i, i + 17)
            if (window.none { it.isLetter() } || window.none { it.isDigit() }) continue
            val s = score(window)
            if (s > bestScore) {
                bestScore = s
                best = window
            }
        }
        // 没有任何可信特征（既非校验通过、也不像品牌前缀）就别往台账里写
        return if (bestScore >= 2) best else null
    }

    private fun score(vin: String): Int {
        var s = 0
        if (checksumOk(vin)) s += 4
        if (BrandBook.builtin.keys.any { vin.startsWith(it) }) s += 2
        if (vin[0].isLetter() && vin[1].isLetter()) s += 1
        return s
    }

    /** VIN 第 9 位校验位（GB 16735 / ISO 3779） */
    fun checksumOk(vin: String): Boolean {
        if (vin.length != 17) return false
        var sum = 0
        for (i in 0 until 17) {
            val value = valueOf(vin[i])
            if (value < 0) return false
            sum += value * WEIGHTS[i]
        }
        val expect = when (val rem = sum % 11) {
            10 -> 'X'
            else -> ('0' + rem)
        }
        return vin[8] == expect
    }

    private fun valueOf(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        'A' -> 1; 'B' -> 2; 'C' -> 3; 'D' -> 4; 'E' -> 5; 'F' -> 6; 'G' -> 7; 'H' -> 8
        'J' -> 1; 'K' -> 2; 'L' -> 3; 'M' -> 4; 'N' -> 5; 'P' -> 7; 'R' -> 9
        'S' -> 2; 'T' -> 3; 'U' -> 4; 'V' -> 5; 'W' -> 6; 'X' -> 7; 'Y' -> 8; 'Z' -> 9
        else -> -1
    }

    // MARK: - 位图工具

    private fun decode(file: File, maxSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        return BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample }
        )
    }

    private fun isDark(bitmap: Bitmap): Boolean {
        val small = scaleDown(bitmap, 96)
        var total = 0L
        var count = 0
        val step = 4
        for (y in 0 until small.height step step) {
            for (x in 0 until small.width step step) {
                val c = small.getPixel(x, y)
                total += ((c shr 16 and 0xFF) * 299 + (c shr 8 and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
                count++
            }
        }
        if (small !== bitmap) runCatching { small.recycle() }
        return count > 0 && total / count < 110
    }

    private fun rotate(source: Bitmap, degrees: Int): Bitmap {
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        return runCatching {
            Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        }.getOrDefault(source)
    }

    /** 反色：白字黑底的钢印反成黑字白底，OCR 命中率明显高一截 */
    private fun invert(source: Bitmap): Bitmap {
        return runCatching {
            val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
            val paint = Paint().apply {
                colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
                    -1f, 0f, 0f, 0f, 255f,
                    0f, -1f, 0f, 0f, 255f,
                    0f, 0f, -1f, 0f, 255f,
                    0f, 0f, 0f, 1f, 0f
                )))
            }
            Canvas(out).drawBitmap(source, 0f, 0f, paint)
            out
        }.getOrDefault(source)
    }

    private fun cropCenter(source: Bitmap, widthRatio: Float, heightRatio: Float): Bitmap? {
        val w = (source.width * widthRatio).toInt()
        val h = (source.height * heightRatio).toInt()
        if (w < 200 || h < 200) return null
        val left = (source.width - w) / 2
        val top = (source.height - h) / 2
        return runCatching {
            val crop = Bitmap.createBitmap(source, left, top, w, h)
            // 放大到 1600 长边，字更大更好认
            scaleDown(crop, 1600)
        }.getOrNull()
    }

    private fun scaleDown(source: Bitmap, maxSide: Int): Bitmap {
        val side = maxOf(source.width, source.height)
        if (side <= maxSide) return source
        val ratio = maxSide.toFloat() / side
        val w = (source.width * ratio).toInt().coerceAtLeast(1)
        val h = (source.height * ratio).toInt().coerceAtLeast(1)
        return runCatching { Bitmap.createScaledBitmap(source, w, h, true) }.getOrDefault(source)
    }
}
