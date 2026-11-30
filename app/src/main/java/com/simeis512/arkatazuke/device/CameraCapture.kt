package com.simeis512.arkatazuke.device

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Camera2 で外向きカメラから JPEG を1枚撮る。XREAL AURA で、システムのカメラアプリでなく
 * 自分のアプリから映像を取れるかを確かめるためのもの。
 * 結果はログ（タグ CameraCapture）と、アプリの外部ファイル領域の JPEG に残す。
 */
object CameraCapture {
    private const val TAG = "CameraCapture"

    /** 最低限捨てるフレーム数（仮の値。実機の様子を見て調整） */
    private const val MIN_WARMUP_FRAMES = 5

    /** 自動露出が収束しなくても、これだけ待ったら撮る（仮の値。30fps で約3秒） */
    private const val MAX_WARMUP_FRAMES = 90

    class Result(val bitmap: Bitmap, val report: String)

    /** BACKWARD_COMPATIBLE な外向き(BACK)カメラのうち最初のもの */
    fun findBackCameraId(manager: CameraManager): String? =
        manager.cameraIdList.firstOrNull { id ->
            val c = manager.getCameraCharacteristics(id)
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
            c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE in caps
        }

    @SuppressLint("MissingPermission")
    suspend fun captureOne(context: Context): Result {
        val manager = context.getSystemService(CameraManager::class.java)
            ?: error("CameraManager を取得できませんでした")
        val id = findBackCameraId(manager) ?: error("外向きカメラが見つかりません")
        val map = manager.getCameraCharacteristics(id)
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: error("ID $id: 出力サイズが不明です")
        val size = map.getOutputSizes(ImageFormat.JPEG).maxBy { it.width * it.height }
        Log.i(TAG, "open camera $id, JPEG $size")

        val thread = HandlerThread("camera-capture").apply { start() }
        val handler = Handler(thread.looper)
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
        var device: CameraDevice? = null
        // 下の2つと frames は、どれも handler のスレッドだけで読み書きする
        var aeConverged = false
        var exposure = "露出情報なし"
        var frames = 0
        try {
            val started = System.currentTimeMillis()
            device = openCamera(manager, id, handler)
            val session = createSession(device, reader, handler)
            val bytes = withTimeout(10_000) {
                suspendCancellableCoroutine<ByteArray> { cont ->
                    var count = 0
                    reader.setOnImageAvailableListener({ r ->
                        val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                        count++
                        val ready = count >= MIN_WARMUP_FRAMES && (aeConverged || count >= MAX_WARMUP_FRAMES)
                        if (ready && cont.isActive) {
                            frames = count
                            val buf = img.planes[0].buffer
                            val data = ByteArray(buf.remaining()).also { buf.get(it) }
                            img.close()
                            cont.resume(data)
                        } else {
                            img.close()
                        }
                    }, handler)
                    val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(reader.surface)
                    }.build()
                    session.setRepeatingRequest(req, object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult,
                        ) {
                            val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                            aeConverged = ae == null ||
                                ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                                ae == CaptureResult.CONTROL_AE_STATE_LOCKED ||
                                ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
                            exposure = "AE=$ae ISO=${result.get(CaptureResult.SENSOR_SENSITIVITY)} " +
                                "露光=${result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.div(1000)}µs"
                        }
                    }, handler)
                }
            }
            session.stopRepeating()
            val elapsed = System.currentTimeMillis() - started
            val file = File(context.getExternalFilesDir(null), "capture_$id.jpg")
            file.writeBytes(bytes)
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: error("JPEG をデコードできませんでした（${bytes.size} バイト）")
            val luma = meanLuma(bmp)
            val report = "ID $id から ${bmp.width}x${bmp.height} を取得（${bytes.size / 1024} KB, " +
                "${elapsed} ms, ${frames}フレーム目, 平均輝度 ${"%.1f".format(luma)}/255）\n$exposure\n保存先: ${file.absolutePath}"
            Log.i(TAG, report)
            return Result(bmp, report)
        } catch (e: Throwable) {
            Log.e(TAG, "capture failed", e)
            throw e
        } finally {
            device?.close()
            reader.close()
            thread.quitSafely()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun openCamera(manager: CameraManager, id: String, handler: Handler): CameraDevice =
        suspendCancellableCoroutine { cont ->
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) = cont.resume(camera)
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("カメラ $id が切断されました"))
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("カメラ $id を開けません（エラー $error）"))
                }
            }, handler)
        }

    @Suppress("DEPRECATION")
    private suspend fun createSession(device: CameraDevice, reader: ImageReader, handler: Handler): CameraCaptureSession =
        suspendCancellableCoroutine { cont ->
            device.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) = cont.resume(session)
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    cont.resumeWithException(IllegalStateException("キャプチャセッションの設定に失敗"))
                }
            }, handler)
        }

    /** 真っ黒な画像が返っていないかを見るための平均輝度（間引いて計算） */
    private fun meanLuma(bmp: Bitmap): Double {
        var sum = 0.0
        var n = 0
        val step = 16
        for (y in 0 until bmp.height step step) for (x in 0 until bmp.width step step) {
            val p = bmp.getPixel(x, y)
            sum += 0.299 * ((p shr 16) and 0xff) + 0.587 * ((p shr 8) and 0xff) + 0.114 * (p and 0xff)
            n++
        }
        return if (n == 0) 0.0 else sum / n
    }
}
