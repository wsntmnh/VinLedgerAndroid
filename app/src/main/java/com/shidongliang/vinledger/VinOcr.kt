package com.shidongliang.vinledger

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 车架号铭牌 / 玻璃钢印的文字识别（不依赖条码）。
 *
 * 现场最常见的拍法是从挡风玻璃外面斜着拍：字串在画面里是竖排的，甚至是倒的，
 * 有的玻璃还有反光和雨点。所以这里把同一张图按 0 / 90 / 270 / 180 度各识别一遍，
 * 任一方向拼出 17 位车架号就返回。
 */
object VinOcr {

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    /** 从拍照文件识别，图片先缩到 1600 长边，既够清晰又快 */
    fun recognizeFile(file: File, maxSide: Int = 1600): String? {
        val bitmap = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val side = maxOf(bounds.outWidth, bounds.outHeight)
            var sample = 1
            while (side / sample > maxSide * 2) sample *= 2
            BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull() ?: return null

        return try {
            recognize(bitmap)
        } finally {
            runCatching { if (!bitmap.isRecycled) bitmap.recycle() }
        }
    }

    fun recognize(bitmap: Bitmap): String? {
        val scaled = scaleDown(bitmap, 1600)
        try {
            for (degrees in intArrayOf(0, 90, 270, 180)) {
                val image = if (degrees == 0) scaled else rotate(scaled, degrees)
                val text = textOf(image) ?: continue
                if (image !== scaled) runCatching { image.recycle() }

                VinUtil.vinFrom(text)?.let { return it }
                // 竖排时 OCR 常常一个字一行，拼成一行再匹配
                val joined = text.lineSequence().joinToString("")
                VinUtil.vinFrom(joined)?.let { return it }
            }
            return null
        } finally {
            if (scaled !== bitmap) runCatching { scaled.recycle() }
        }
    }

    /** 识别整段文字（失败返回 null），阻塞调用，必须放在 IO 线程 */
    fun textOf(bitmap: Bitmap): String? = runCatching {
        val result = Tasks.await(
            recognizer.process(InputImage.fromBitmap(bitmap, 0)),
            6,
            TimeUnit.SECONDS
        )
        result.text.ifBlank { null }
    }.getOrNull()

    fun rotate(source: Bitmap, degrees: Int): Bitmap {
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        return runCatching {
            Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        }.getOrDefault(source)
    }

    fun scaleDown(source: Bitmap, maxSide: Int): Bitmap {
        val side = maxOf(source.width, source.height)
        if (side <= maxSide) return source
        val ratio = maxSide.toFloat() / side
        val w = (source.width * ratio).toInt().coerceAtLeast(1)
        val h = (source.height * ratio).toInt().coerceAtLeast(1)
        return runCatching { Bitmap.createScaledBitmap(source, w, h, true) }.getOrDefault(source)
    }
}
