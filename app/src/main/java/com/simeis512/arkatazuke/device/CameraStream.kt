package com.simeis512.arkatazuke.device

import android.annotation.SuppressLint
import android.content.Context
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
import com.simeis512.arkatazuke.scan.CameraModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Camera2 で外向きカメラを開いたままにし、必要なときに最新の JPEG を1枚もらう。
 * 部屋スキャン中は開きっぱなしにして、撮るたびに露出が落ち着くのを待たなくてよいようにする。
 */
class CameraStream private constructor(
    val cameraId: String,
    val model: CameraModel,
    private val thread: HandlerThread,
    private val handler: Handler,
    private val reader: ImageReader,
    private val device: CameraDevice,
    private val session: CameraCaptureSession,
) : AutoCloseable {

    /** 撮れた1枚 */
    class Frame(val jpeg: ByteArray, val sensorTimestampNs: Long, val exposure: String, val frameNumber: Int)

    // 以下は handler のスレッドだけで読み書きする
    private var aeConverged = false
    private var exposure = "露出情報なし"
    private var frameCount = 0
    private var waiter: CompletableDeferred<Frame>? = null
    private var minFrame = 0

    private fun start() {
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            frameCount++
            val w = waiter
            if (w != null && frameCount >= minFrame && (aeConverged || frameCount >= MAX_WARMUP_FRAMES)) {
                val buf = img.planes[0].buffer
                val data = ByteArray(buf.remaining()).also { buf.get(it) }
                waiter = null
                w.complete(Frame(data, img.timestamp, exposure, frameCount))
            }
            img.close()
        }, handler)
        val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(reader.surface)
        }.build()
        session.setRepeatingRequest(req, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                aeConverged = ae == null ||
                    ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                    ae == CaptureResult.CONTROL_AE_STATE_LOCKED ||
                    ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
                exposure = "AE=$ae 露光=${result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.div(1000)}µs"
            }
        }, handler)
    }

    /** 次に届くフレームを1枚もらう。開いた直後は露出が落ち着くまで待つ */
    suspend fun nextFrame(timeoutMs: Long = 10_000): Frame {
        val d = CompletableDeferred<Frame>()
        handler.post {
            minFrame = maxOf(MIN_WARMUP_FRAMES, frameCount + 1)
            waiter?.cancel()
            waiter = d
        }
        return withTimeout(timeoutMs) { d.await() }
    }

    override fun close() {
        runCatching { session.stopRepeating() }
        device.close()
        reader.close()
        thread.quitSafely()
    }

    companion object {
        private const val TAG = "CameraStream"

        /** 最低限捨てるフレーム数（仮の値。実機の様子を見て調整） */
        private const val MIN_WARMUP_FRAMES = 5

        /** 自動露出が収束しなくても、これだけ待ったら撮る（仮の値。30fps で約3秒） */
        private const val MAX_WARMUP_FRAMES = 90

        /** BACKWARD_COMPATIBLE な外向き(BACK)カメラのうち最初のもの */
        fun findBackCameraId(manager: CameraManager): String? =
            manager.cameraIdList.firstOrNull { id ->
                val c = manager.getCameraCharacteristics(id)
                val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE in caps
            }

        /** 画像の点を3Dに戻すためのカメラモデル。内部パラメータがなければ焦点距離とセンサーサイズから見積もる */
        fun cameraModel(c: CameraCharacteristics, width: Int, height: Int): CameraModel {
            val intrinsics = c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
            val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            return when {
                intrinsics != null && intrinsics[0] > 0f -> CameraModel.fromIntrinsics(width, height, intrinsics)
                focal != null && sensor != null && sensor.width > 0f ->
                    CameraModel.fromPhysical(width, height, focal, sensor.width)
                else -> CameraModel.fallback(width, height)
            }
        }

        @SuppressLint("MissingPermission")
        suspend fun open(context: Context): CameraStream {
            val manager = context.getSystemService(CameraManager::class.java)
                ?: error("CameraManager を取得できませんでした")
            val id = findBackCameraId(manager) ?: error("外向きカメラが見つかりません")
            val chars = manager.getCameraCharacteristics(id)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: error("ID $id: 出力サイズが不明です")
            val size = map.getOutputSizes(ImageFormat.JPEG).maxBy { it.width * it.height }
            val model = cameraModel(chars, size.width, size.height)
            Log.i(TAG, "open camera $id, JPEG $size, 水平画角 ${"%.1f".format(model.horizontalFovDeg)}°")

            val thread = HandlerThread("camera-stream").apply { start() }
            val handler = Handler(thread.looper)
            val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
            var device: CameraDevice? = null
            try {
                device = openCamera(manager, id, handler)
                val session = createSession(device, reader, handler)
                return CameraStream(id, model, thread, handler, reader, device, session).also { it.start() }
            } catch (e: Throwable) {
                device?.close()
                reader.close()
                thread.quitSafely()
                throw e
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
    }
}
