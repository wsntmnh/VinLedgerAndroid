package com.shidongliang.vinledger

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.Rect
import android.util.Size
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * ML Kit 条码分析（二维码 + 一维条形码 + 车架号钢印数字串）：
 * - 第一遍只识别取景框内的区域，框外内容不触发
 * - 第二遍把同一高度带横向放宽到整幅宽度：一维条码比取景框长时，第一遍会被截断识别不到，靠这一遍兜底
 * - 每两帧取一帧，降低发热；识别成功后短暂冷却，避免连拍重复
 */
class BarcodeAnalyzer(
    private val gate: () -> Boolean,
    private val roiFraction: () -> FloatArray,
    private val onResult: (String, String) -> Unit
) : ImageAnalysis.Analyzer {

    private val options = BarcodeScannerOptions.Builder()
        .setBarcodeFormats(
            Barcode.FORMAT_QR_CODE,
            Barcode.FORMAT_CODE_128,
            Barcode.FORMAT_CODE_39,
            Barcode.FORMAT_CODE_93,
            Barcode.FORMAT_CODABAR,
            Barcode.FORMAT_EAN_8,
            Barcode.FORMAT_EAN_13,
            Barcode.FORMAT_UPC_A,
            Barcode.FORMAT_UPC_E,
            Barcode.FORMAT_ITF,
            Barcode.FORMAT_PDF417,
            Barcode.FORMAT_AZTEC,
            Barcode.FORMAT_DATA_MATRIX
        )
        .build()

    private val scanner = BarcodeScanning.getClient(options)
    private var lastAt = 0L
    private var busy = false
    private var frameIndex = 0

    override fun analyze(image: ImageProxy) {
        frameIndex++
        if (busy || !gate() || frameIndex % 2 != 0) {
            image.close()
            return
        }
        busy = true
        val rotation = image.imageInfo.rotationDegrees
        val owned = ArrayList<Bitmap>(3)
        try {
            val full = image.toBitmap()
            owned.add(full)
            val regions = regionsFor(full, roiFraction(), rotation)
            var index = 0

            fun finish() {
                runCatching { image.close() }
                owned.forEach { runCatching { it.recycle() } }
                owned.clear()
                busy = false
            }

            fun next() {
                if (index >= regions.size) {
                    finish()
                    return
                }
                val region = regions[index]
                index++
                val target = if (region == null) {
                    full
                } else {
                    runCatching {
                        Bitmap.createBitmap(full, region.left, region.top, region.width(), region.height())
                    }.getOrNull()?.also { owned.add(it) }
                }
                if (target == null) {
                    next()
                    return
                }
                scanner.process(InputImage.fromBitmap(target, rotation))
                    .addOnSuccessListener { list ->
                        val hit = list.firstOrNull { !it.rawValue.isNullOrBlank() }
                        if (hit != null) {
                            val now = System.currentTimeMillis()
                            if (now - lastAt >= COOLDOWN_MS) {
                                lastAt = now
                                onResult(contentOf(hit), formatName(hit.format))
                            }
                            finish()
                        } else {
                            next()
                        }
                    }
                    .addOnFailureListener { next() }
                    .addOnCanceledListener { next() }
            }
            next()
        } catch (t: Throwable) {
            runCatching { image.close() }
            owned.forEach { runCatching { it.recycle() } }
            busy = false
        }
    }

    /**
     * 返回两遍要识别的区域：
     * 1) 取景框内（严格框内）
     * 2) 横向放宽到整幅宽度的条带（高度仍取取景框范围），给超出框宽的长条码兜底
     */
    private fun regionsFor(full: Bitmap, f: FloatArray, rotation: Int): List<Rect?> {
        if (f.size != 4) return listOf(null)
        val w = full.width
        val h = full.height
        if (w <= 160 || h <= 160) return listOf(null)

        val dx0 = f[0]
        val dy0 = f[1]
        val dx1 = f[2]
        val dy1 = f[3]
        val box = when (rotation) {
            90 -> Rect(
                ((1f - dy1) * w).toInt(), (dx0 * h).toInt(),
                ((1f - dy0) * w).toInt(), (dx1 * h).toInt()
            )
            270 -> Rect(
                (dy0 * w).toInt(), ((1f - dx1) * h).toInt(),
                (dy1 * w).toInt(), ((1f - dx0) * h).toInt()
            )
            else -> Rect(
                (dx0 * w).toInt(), (dy0 * h).toInt(),
                (dx1 * w).toInt(), (dy1 * h).toInt()
            )
        }

        val x0 = box.left.coerceIn(0, w - MIN_SIDE)
        val y0 = box.top.coerceIn(0, h - MIN_SIDE)
        val x1 = box.right.coerceIn(x0 + MIN_SIDE, w)
        val y1 = box.bottom.coerceIn(y0 + MIN_SIDE, h)
        val inner = Rect(x0, y0, x1, y1)

        val bandTop = y0.coerceIn(0, h - MIN_SIDE)
        val bandBottom = y1.coerceIn(bandTop + MIN_SIDE, h)
        val wide = Rect((w * 0.02f).toInt(), bandTop, (w * 0.98f).toInt(), bandBottom)

        return listOf(inner, wide)
    }

    companion object {
        private const val MIN_SIDE = 96
        private const val COOLDOWN_MS = 1200L

        /** 一维码带回车换行和首尾空白，清掉；二维码保留原文结构，只 trim */
        fun contentOf(barcode: Barcode): String {
            val raw = barcode.rawValue.orEmpty()
            return if (isOneDimensional(barcode.format)) {
                raw.replace("\r", "").replace("\n", "").trim()
            } else {
                raw.trim()
            }
        }

        fun isOneDimensional(format: Int): Boolean = when (format) {
            Barcode.FORMAT_CODE_128, Barcode.FORMAT_CODE_39, Barcode.FORMAT_CODE_93,
            Barcode.FORMAT_CODABAR, Barcode.FORMAT_EAN_8, Barcode.FORMAT_EAN_13,
            Barcode.FORMAT_UPC_A, Barcode.FORMAT_UPC_E, Barcode.FORMAT_ITF -> true
            else -> false
        }

        fun formatName(format: Int): String = when (format) {
            Barcode.FORMAT_QR_CODE -> "QR Code"
            Barcode.FORMAT_CODE_128 -> "Code 128"
            Barcode.FORMAT_CODE_39 -> "Code 39"
            Barcode.FORMAT_CODE_93 -> "Code 93"
            Barcode.FORMAT_CODABAR -> "Codabar"
            Barcode.FORMAT_EAN_8 -> "EAN-8"
            Barcode.FORMAT_EAN_13 -> "EAN-13"
            Barcode.FORMAT_UPC_A -> "UPC-A"
            Barcode.FORMAT_UPC_E -> "UPC-E"
            Barcode.FORMAT_ITF -> "ITF"
            Barcode.FORMAT_PDF417 -> "PDF417"
            Barcode.FORMAT_AZTEC -> "Aztec"
            Barcode.FORMAT_DATA_MATRIX -> "Data Matrix"
            else -> "条形码"
        }
    }
}

@Composable
fun CameraPreview(
    scanEnabled: Boolean,
    torchOn: Boolean,
    captureTick: Int,
    boxWidthDp: Float,
    boxHeightDp: Float,
    onResult: (String, String) -> Unit,
    onCapture: (File?) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val configuration = LocalConfiguration.current
    val controller = remember { LifecycleCameraController(context) }
    val executor: ExecutorService = remember { Executors.newSingleThreadExecutor() }
    val captureExecutor: ExecutorService = remember { Executors.newSingleThreadExecutor() }

    val gate = rememberUpdatedState(scanEnabled)
    val callback = rememberUpdatedState(onResult)
    val captureCallback = rememberUpdatedState(onCapture)

    // 取景框占画面的比例，略放大留余量，避免手抖把码切在边线上
    val roi = remember(boxWidthDp, boxHeightDp, configuration.screenWidthDp, configuration.screenHeightDp) {
        val wFrac = (boxWidthDp / configuration.screenWidthDp.toFloat()).coerceIn(0.3f, 1f) * 1.12f
        val hFrac = (boxHeightDp / configuration.screenHeightDp.toFloat()).coerceIn(0.15f, 1f) * 1.35f
        val left = ((1f - wFrac) / 2f).coerceIn(0f, 0.4f)
        val top = ((1f - hFrac) / 2f).coerceIn(0f, 0.45f)
        floatArrayOf(left, top, 1f - left, 1f - top)
    }
    val roiState = rememberUpdatedState(roi)

    DisposableEffect(Unit) {
        controller.setEnabledUseCases(CameraController.IMAGE_CAPTURE or CameraController.IMAGE_ANALYSIS)
        // 一维条码需要更细的像素，默认 640×480 远距离常常解不出来
        runCatching {
            controller.setImageAnalysisResolutionSelector(
                ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(1280, 720),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()
            )
        }
        val analyzer = BarcodeAnalyzer({ gate.value }, { roiState.value }, { value, format ->
            callback.value(value, format)
        })
        controller.setImageAnalysisAnalyzer(executor, analyzer)
        onDispose {
            runCatching { controller.unbind() }
            executor.shutdown()
            captureExecutor.shutdown()
        }
    }

    LaunchedEffect(lifecycleOwner) {
        runCatching {
            controller.bindToLifecycle(lifecycleOwner)
            controller.isTapToFocusEnabled = true
            controller.isPinchToZoomEnabled = true
            controller.imageCaptureFlashMode = ImageCapture.FLASH_MODE_AUTO
        }
    }

    LaunchedEffect(torchOn) {
        runCatching { controller.enableTorch(torchOn) }
    }

    LaunchedEffect(captureTick) {
        if (captureTick <= 0) return@LaunchedEffect
        val file = File(context.cacheDir, "scan_${System.currentTimeMillis()}.jpg")
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        runCatching {
            controller.takePicture(options, captureExecutor, object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    captureCallback.value(file)
                }

                override fun onError(exception: ImageCaptureException) {
                    captureCallback.value(null)
                }
            })
        }.onFailure { captureCallback.value(null) }
    }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            PreviewView(ctx).apply {
                this.controller = controller
                scaleType = PreviewView.ScaleType.FILL_CENTER
                setBackgroundColor(AndroidColor.BLACK)
            }
        }
    )
}
