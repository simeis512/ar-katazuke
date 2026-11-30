package com.simeis512.arkatazuke.scan

import android.graphics.Color
import android.view.View
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.FloatSize2d
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.PanelEntity
import androidx.xr.scenecore.scene

/**
 * 2点を結ぶ細い線を空間に出す。ゴーストを探した方向や、ラベルを奥行き方向に動かす線を見せる。
 * 細長いパネルを、線の向きに沿わせ、面を頭の方へ向けて置く。
 */
class RayLine(
    private val session: Session,
    private val color: Int = Color.argb(200, 80, 220, 255),
    private val widthM: Float = WIDTH_M,
) {
    private var panel: PanelEntity? = null

    /** from から to へ線を出す（どちらも ARCore の空間）。head は面を向ける先 */
    fun show(from: Vector3, to: Vector3, head: Vector3) {
        val pose = linePose(from, to, head) ?: return hide()
        val length = Vector3.distance(from, to)
        val scene = session.scene
        val inActivity = scene.perceptionSpace.transformPoseTo(pose, scene.activitySpace)
        val p = panel ?: runCatching {
            val v = View(session.context).apply { setBackgroundColor(color) }
            PanelEntity.create(session, v, FloatSize2d(widthM, length), "ray", inActivity, scene.activitySpace)
        }.getOrNull()?.also { panel = it } ?: return
        p.size = FloatSize2d(widthM, length)
        p.setPose(inActivity)
        p.setEnabled(true)
    }

    fun hide() {
        panel?.setEnabled(false)
    }

    fun dispose() {
        panel?.let { runCatching { it.parent = null } }
        panel = null
    }

    companion object {
        private const val WIDTH_M = 0.006f

        /** 線の中点に置き、パネルの縦 (+Y) を線の向きに、表 (+Z) をできるだけ頭へ向ける姿勢 */
        fun linePose(from: Vector3, to: Vector3, head: Vector3): Pose? {
            val along = to - from
            if (along.length < 1e-3f) return null
            val dir = along.toNormalized()
            val mid = (from + to) / 2f
            var facing = head - mid
            facing -= dir * (facing dot dir)
            if (facing.length < 1e-4f) facing = if (kotlin.math.abs(dir.y) < 0.9f) Vector3.Up - dir * dir.y else Vector3.Right
            return Pose(mid, Quaternion.fromLookTowards(facing.toNormalized(), dir))
        }
    }
}
