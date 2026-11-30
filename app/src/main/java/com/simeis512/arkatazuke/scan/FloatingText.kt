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
 * 空間に浮かべる文字の板1枚。アンカーは使わず、ARCore の空間の姿勢をアプリの空間に変換して置く。
 * 撮影のカウントダウン（目の前）や、ラベルの移動先の候補（ゴースト）に使う。
 */
class FloatingText(
    private val session: Session,
    private val widthM: Float,
    private val heightM: Float,
    private val textSp: Float,
    private val background: Int,
    private val textColor: Int = Color.WHITE,
) {
    /** タップされたとき（null なら何もしない） */
    var onClick: (() -> Unit)? = null

    private var panel: PanelEntity? = null
    private var view: TextView? = null

    /** pose（ARCore の空間）に text を出す */
    fun show(pose: Pose, text: String) {
        val scene = session.scene
        val inActivity = scene.perceptionSpace.transformPoseTo(pose, scene.activitySpace)
        val p = panel ?: runCatching {
            val v = TextView(session.context).apply {
                setOnClickListener { onClick?.invoke() }
                gravity = Gravity.CENTER
                setTextColor(textColor)
                setShadowLayer(6f, 0f, 0f, Color.BLACK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
                background = GradientDrawable().apply {
                    cornerRadius = 32f
                    setColor(this@FloatingText.background)
                }
            }
            view = v
            PanelEntity.create(session, v, FloatSize2d(widthM, heightM), "floating-text", inActivity, scene.activitySpace)
        }.getOrNull()?.also { panel = it } ?: return
        view?.text = text
        p.setPose(inActivity)
        p.setEnabled(true)
    }

    /** head（頭の姿勢）の正面 offset の位置に出す */
    fun showInFront(head: Pose, text: String, offset: Vector3 = IN_FRONT) =
        show(head compose Pose(offset, Quaternion.Identity), text)

    fun update(text: String) {
        view?.text = text
    }

    fun hide() {
        panel?.setEnabled(false)
    }

    fun dispose() {
        panel?.let { runCatching { it.parent = null } }
        panel = null
        view = null
    }

    companion object {
        /** 目の前 0.8m、少し下（視線をふさぎすぎない位置） */
        val IN_FRONT = Vector3(0f, -0.08f, -0.8f)

        fun countdown(session: Session) = FloatingText(session, 0.2f, 0.1f, 40f, Color.argb(170, 20, 20, 20))

        /** ラベルの移動先の候補（ゴースト）。半透明の灰色 */
        fun ghost(session: Session) = FloatingText(session, 0.24f, 0.06f, 20f, Color.argb(120, 90, 90, 90))
    }
}
