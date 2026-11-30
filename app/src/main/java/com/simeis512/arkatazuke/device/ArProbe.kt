package com.simeis512.arkatazuke.device

import android.content.Context
import android.os.Build
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Log
import androidx.xr.arcore.Anchor
import androidx.xr.arcore.AnchorCreateSuccess
import androidx.xr.arcore.ArDevice
import androidx.xr.arcore.Depth
import androidx.xr.arcore.RenderViewpoint
import androidx.xr.arcore.Plane
import androidx.xr.arcore.hitTest
import androidx.xr.runtime.AnchorPersistenceMode
import androidx.xr.runtime.Config
import androidx.xr.runtime.DepthEstimationMode
import androidx.xr.runtime.DeviceTrackingMode
import androidx.xr.runtime.PlaneTrackingMode
import androidx.xr.runtime.Session
import androidx.xr.runtime.SessionConfigureSuccess
import androidx.xr.runtime.SessionConfigureUnknownError
import androidx.xr.runtime.math.Ray
import androidx.xr.runtime.math.Vector3
import kotlinx.coroutines.delay

/**
 * ステップ2の前に、AURA で ARCore for Jetpack XR のどの機能が動くかを確かめる。
 * 頭の位置（ArDevice）、平面検出、ヒットテスト、アンカーと永続化、
 * そして ARCore を動かしたまま Camera2 で撮れるか、を順に試してログ（タグ ArProbe）に出す。
 */
object ArProbe {
    private const val TAG = "ArProbe"

    /** 平面が見つかるのを待つ時間（仮の値） */
    private const val WAIT_PLANES_MS = 6_000L

    suspend fun run(context: Context, session: Session): String {
        val lines = mutableListOf<String>()
        fun log(s: String) {
            Log.i(TAG, s)
            lines += s
        }

        val configured = runCatching {
            session.configure(
                Config.Builder(session.config)
                    .setDeviceTracking(DeviceTrackingMode.SPATIAL)
                    .setPlaneTracking(PlaneTrackingMode.HORIZONTAL_AND_VERTICAL)
                    .setAnchorPersistence(AnchorPersistenceMode.LOCAL)
                    .build()
            )
        }
        log("configure: ${configured.fold({ it.javaClass.simpleName }, { "例外 ${it.javaClass.simpleName}: ${it.message}" })}")
        if (configured.getOrNull() !is SessionConfigureSuccess) return lines.joinToString("\n")

        val device = ArDevice.getInstance(session)
        val planes = Plane.subscribe(session)
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < WAIT_PLANES_MS) {
            delay(1_000)
            val d = device.state.value
            val t = d.devicePose.translation
            log("頭 ${d.trackingState} 位置(%.2f, %.2f, %.2f) 平面 %d 枚".format(t.x, t.y, t.z, planes.value.size))
        }
        planes.value.forEach { p ->
            val s = p.state.value
            val c = s.centerPose.translation
            log("平面 ${p.type} ${s.label} ${s.trackingState} 中心(%.2f, %.2f, %.2f) %.2fx%.2fm"
                .format(c.x, c.y, c.z, s.extents.width, s.extents.height))
        }

        // 頭の正面と、少し下向きへヒットテスト
        val head = device.state.value.devicePose
        for ((name, dir) in listOf("正面" to Vector3(0f, 0f, -1f), "下向き45°" to Vector3(0f, -1f, -1f).toNormalized())) {
            val ray = Ray(head.translation, head.rotation * dir)
            val hits = runCatching { hitTest(session, ray) }
            log("hitTest $name: " + hits.fold(
                { h -> if (h.isEmpty()) "なし" else h.take(2).joinToString { "%.2fm %s".format(it.distance, it.trackable.javaClass.simpleName) } },
                { "例外 ${it.message}" },
            ))
        }

        // アンカーの作成と永続化
        val anchorResult = runCatching { Anchor.create(session, head) }
        log("Anchor.create: ${anchorResult.fold({ it.javaClass.simpleName }, { "例外 ${it.message}" })}")
        (anchorResult.getOrNull() as? AnchorCreateSuccess)?.anchor?.let { anchor ->
            val uuid = runCatching { kotlinx.coroutines.withTimeout(5_000) { anchor.persist() } }
            log("Anchor.persist: ${uuid.fold({ it.toString() }, { "失敗 ${it.javaClass.simpleName}: ${it.message}" })}")
            uuid.getOrNull()?.let { runCatching { Anchor.unpersist(session, it) } }
            anchor.detach()
        }

        log(describeCameraGeometry(context))
        probeDepth(session).forEach(::log)

        // ARCore を動かしたまま Camera2 で撮る
        val shot = runCatching { CameraCapture.captureOne(context) }
        log("ARCore 動作中の Camera2: ${shot.fold({ it.report.lineSequence().first() }, { "失敗 ${it.javaClass.simpleName}: ${it.message}" })}")
        return lines.joinToString("\n")
    }

    /** 深度推定（DepthEstimationMode）が使えるか。左右の表示の視点と深度マップを調べる */
    private suspend fun probeDepth(session: Session): List<String> = buildList {
        for (mode in listOf(DepthEstimationMode.SMOOTH_ONLY, DepthEstimationMode.RAW_ONLY)) {
            val r = runCatching { session.configure(Config.Builder(session.config).setDepthEstimation(mode).build()) }
            add("深度 $mode configure: ${r.fold({ it.javaClass.simpleName + ((it as? SessionConfigureUnknownError)?.errorMessage ?: "") }, { "例外 $it" })}")
            if (r.getOrNull() !is SessionConfigureSuccess) continue
            delay(2_000)
            for ((name, get) in listOf<Pair<String, () -> Depth>>(
                "left" to { Depth.left(session) }, "right" to { Depth.right(session) }, "mono" to { Depth.mono(session) },
            )) {
                val d = runCatching(get)
                val depth = d.getOrNull()
                if (depth == null) { add("Depth.$name: ${d.exceptionOrNull()?.message}"); continue }
                val st = depth.state.value
                val map = st.smoothDepthMap ?: st.rawDepthMap
                val center = map?.let { it.get((st.height / 2) * st.width + st.width / 2) }
                add("Depth.$name: ${st.width}x${st.height} smooth=${st.smoothDepthMap != null} raw=${st.rawDepthMap != null} 中央=${center}m")
            }
            for ((name, get) in listOf<Pair<String, () -> RenderViewpoint>>(
                "left" to { RenderViewpoint.left(session) }, "mono" to { RenderViewpoint.mono(session) },
            )) {
                val v = runCatching(get).getOrNull()?.state?.value
                if (v == null) { add("RenderViewpoint.$name: なし"); continue }
                val f = v.fieldOfView
                add("RenderViewpoint.$name: localPose=${v.localPose.translation} 画角 左%.1f 右%.1f 上%.1f 下%.1f°".format(
                    Math.toDegrees(f.angleLeft.toDouble()), Math.toDegrees(f.angleRight.toDouble()),
                    Math.toDegrees(f.angleUp.toDouble()), Math.toDegrees(f.angleDown.toDouble())))
            }
            break
        }
        runCatching { session.configure(Config.Builder(session.config).setDepthEstimation(DepthEstimationMode.DISABLED).build()) }
    }

    /** 外向きカメラの内部パラメータと取り付け位置（LENS_POSE_*）。カメラ画像の点を3Dに戻すのに使う */
    fun describeCameraGeometry(context: Context): String {
        val manager = context.getSystemService(CameraManager::class.java) ?: return "CameraManager なし"
        val id = CameraStream.findBackCameraId(manager) ?: return "外向きカメラなし"
        val c = manager.getCameraCharacteristics(id)
        return buildString {
            append("カメラ $id: ")
            append("内部パラメータ=").append(c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.joinToString())
            append(" 焦点距離=").append(c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString())
            append("mm センサー=").append(c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE))
            append(" 画素配列=").append(c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE))
            append(" 有効領域=").append(c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE))
            append(" 向き=").append(c.get(CameraCharacteristics.SENSOR_ORIENTATION))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                append(" LENS_POSE_REFERENCE=").append(c.get(CameraCharacteristics.LENS_POSE_REFERENCE))
            }
            append(" 平行移動=").append(c.get(CameraCharacteristics.LENS_POSE_TRANSLATION)?.joinToString())
            append(" 回転=").append(c.get(CameraCharacteristics.LENS_POSE_ROTATION)?.joinToString())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                append(" 歪み=").append(c.get(CameraCharacteristics.LENS_DISTORTION)?.joinToString())
            }
        }
    }
}
