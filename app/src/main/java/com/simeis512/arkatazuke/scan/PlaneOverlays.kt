package com.simeis512.arkatazuke.scan

import android.graphics.Bitmap
import android.graphics.Color
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView
import androidx.xr.arcore.Plane
import androidx.xr.arcore.PlaneLabel
import androidx.xr.arcore.TrackingState
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.FloatSize2d
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.PanelEntity
import androidx.xr.scenecore.scene
import java.nio.FloatBuffer

/**
 * ARCore が見つけた平面（床・机・壁など）を、半透明の色つきの板として AR で見せる。
 * 部屋をどこまで見回せたか（マッピングの進み具合）を確かめるためのもの。
 * アンカーは使わず、ARCore の空間の姿勢をアプリの空間に変換して置く（アンカーの上限を物のラベルに残すため）。
 */
class PlaneOverlays(private val session: Session) {
    private class Overlay(val panel: PanelEntity, val view: TextView, var label: PlaneLabel)

    private val overlays = mutableMapOf<Plane, Overlay>()
    var visible = true
        set(value) {
            field = value
            overlays.values.forEach { it.panel.setEnabled(value) }
        }

    /** 平面の一覧に合わせて板を作る・動かす・消す */
    fun update() {
        val scene = session.scene
        val current = Plane.subscribe(session).value
            .filter { val s = it.state.value; s.trackingState == TrackingState.TRACKING && s.subsumedBy == null }
            .toSet()
        (overlays.keys - current).forEach { overlays.remove(it)?.panel?.dispose() }
        for (plane in current) {
            val s = plane.state.value
            if (s.extents.width < MIN_SIZE_M || s.extents.height < MIN_SIZE_M) continue
            // 平面のローカル y が法線。パネルの表 (+Z) を法線に向けるため x 軸まわりに -90 度回す
            val flat = Pose(s.centerPose.translation, s.centerPose.rotation * LAY_FLAT)
            val pose = scene.perceptionSpace.transformPoseTo(flat, scene.activitySpace)
            val size = FloatSize2d(s.extents.width, s.extents.height)
            val overlay = overlays[plane]
            if (overlay == null) {
                val view = overlayView(s.label)
                val panel = runCatching {
                    PanelEntity.create(session, view, size, "plane", pose, scene.activitySpace)
                }.getOrNull() ?: continue
                panel.setEnabled(visible)
                overlays[plane] = Overlay(panel, view, s.label)
            } else {
                overlay.panel.setPose(pose)
                overlay.panel.size = size
                if (overlay.label != s.label) {
                    overlay.label = s.label
                    style(overlay.view, s.label)
                }
            }
        }
    }

    fun clear() {
        overlays.values.forEach { it.panel.dispose() }
        overlays.clear()
    }

    private fun overlayView(label: PlaneLabel) = TextView(session.context).apply {
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
        style(this, label)
    }

    private fun style(view: TextView, label: PlaneLabel) {
        val (name, color) = when (label) {
            PlaneLabel.FLOOR -> "床" to Color.argb(70, 40, 200, 90)
            PlaneLabel.TABLE -> "机" to Color.argb(80, 240, 170, 30)
            PlaneLabel.WALL -> "壁" to Color.argb(45, 60, 130, 240)
            PlaneLabel.CEILING -> "天井" to Color.argb(35, 180, 80, 220)
            else -> "" to Color.argb(45, 200, 200, 200)
        }
        view.text = name
        view.setBackgroundColor(color)
    }

    companion object {
        /** これより小さい平面は出さない（メートル） */
        private const val MIN_SIZE_M = 0.2f
        private val LAY_FLAT = Quaternion.fromAxisAngle(Vector3.Right, -90f)
    }
}

/** 深度マップを色つきの画像にする（近い=赤、遠い=青）。マッピングの様子をパネルで見せる用 */
object DepthImage {
    /** provisional: 色を付ける距離の範囲（メートル） */
    private const val NEAR_M = 0.3f
    private const val FAR_M = 4f

    fun toBitmap(width: Int, height: Int, depth: FloatBuffer, step: Int = 2): Bitmap {
        val w = width / step
        val h = height / step
        val pixels = IntArray(w * h)
        val hsv = FloatArray(3)
        hsv[1] = 0.9f
        hsv[2] = 1f
        for (y in 0 until h) for (x in 0 until w) {
            val d = depth.get(y * step * width + x * step)
            pixels[y * w + x] = if (d <= 0f || d.isNaN()) Color.BLACK else {
                val t = ((d - NEAR_M) / (FAR_M - NEAR_M)).coerceIn(0f, 1f)
                hsv[0] = t * 240f
                Color.HSVToColor(hsv)
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }
}
