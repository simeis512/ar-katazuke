package com.simeis512.arkatazuke.scan

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.FloatSize2d
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.PanelEntity
import androidx.xr.scenecore.scene

/**
 * 撮影までのカウントダウンを目の前に出す。いつ撮られるかが分かるように。
 * カウントダウン中は頭が止まっているので、出し始めたときの頭の正面に置いたままにする。
 */
class CountdownDisplay(private val session: Session) {
    private var panel: PanelEntity? = null
    private var view: TextView? = null

    /** head（ARCore の空間の頭の姿勢）の正面に text を出す */
    fun show(head: Pose, text: String) {
        val scene = session.scene
        val inFront = head compose Pose(OFFSET, Quaternion.Identity)
        val pose = scene.perceptionSpace.transformPoseTo(inFront, scene.activitySpace)
        val p = panel ?: runCatching {
            val v = TextView(session.context).apply {
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 40f)
                background = GradientDrawable().apply {
                    cornerRadius = 48f
                    setColor(Color.argb(170, 20, 20, 20))
                }
            }
            view = v
            PanelEntity.create(session, v, FloatSize2d(WIDTH_M, HEIGHT_M), "countdown", pose, scene.activitySpace)
        }.getOrNull()?.also { panel = it } ?: return
        view?.text = text
        p.setPose(pose)
        p.setEnabled(true)
    }

    fun update(text: String) {
        view?.text = text
    }

    fun hide() {
        panel?.setEnabled(false)
    }

    fun dispose() {
        panel?.dispose()
        panel = null
        view = null
    }

    companion object {
        /** 目の前 0.8m、少し下（視線をふさぎすぎない位置） */
        private val OFFSET = Vector3(0f, -0.08f, -0.8f)
        private const val WIDTH_M = 0.2f
        private const val HEIGHT_M = 0.1f
    }
}
