package com.simeis512.arkatazuke.scan

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.FloatSize2d
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.PanelEntity
import androidx.xr.scenecore.scene

/**
 * 撮影した画像を、撮った場所（そのときの頭の少し前・上）に小さな写真として浮かべる。
 * 写真の下に「📷3 Gemini で解析中…」のような状態を出し、解析が終わっても残す。
 * ラベルにポインターを合わせると、そのラベルを見つけた写真を強調し、写真からラベルへ線を引く。
 *
 * アンカーは使わない（アンカーは約16個までなので物のラベルに回す）。ARCore の空間の位置をアプリの空間に直して置く。
 */
class KeyframePhotos(private val session: Session) {
    private class Photo(val panel: PanelEntity, val caption: TextView, val pose: Pose)

    private val photos = mutableMapOf<Int, Photo>()
    private val link = RayLine(session, Color.argb(220, 255, 255, 255), 0.004f)
    private var highlighted: Int? = null

    var visible: Boolean = true
        set(value) {
            field = value
            photos.values.forEach { runCatching { it.panel.setEnabled(value) } }
            if (!value) unhighlight()
        }

    /** head（撮ったときの頭の姿勢、ARCore の空間）の前に写真を出す。同じ id があれば置き換える */
    fun show(id: Int, head: Pose, bitmap: Bitmap?, caption: String) {
        remove(id)
        val pose = photoPose(head)
        val context = session.context
        val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            bitmap?.let { setImageBitmap(it) }
        }
        val text = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            this.text = caption
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(8, 8, 8, 8)
            background = GradientDrawable().apply {
                cornerRadius = 16f
                setColor(Color.argb(200, 30, 30, 30))
            }
            addView(image, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 4f))
            addView(text, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        val scene = session.scene
        val inActivity = scene.perceptionSpace.transformPoseTo(pose, scene.activitySpace)
        runCatching {
            PanelEntity.create(session, root, FloatSize2d(WIDTH_M, HEIGHT_M), "keyframe-$id", inActivity, scene.activitySpace)
        }.getOrNull()?.let {
            it.setEnabled(visible)
            photos[id] = Photo(it, text, pose)
        }
    }

    fun setCaption(id: Int, caption: String) {
        photos[id]?.caption?.text = caption
    }

    /** ラベル（target、ARCore の空間）を見つけた写真を強調し、写真から線を引く。id が null なら戻す */
    fun highlight(id: Int?, target: Vector3?, head: Vector3?) {
        if (id == null || target == null || !visible) return unhighlight()
        val photo = photos[id] ?: return unhighlight()
        if (highlighted != id) {
            unhighlight()
            highlighted = id
            runCatching { photo.panel.setScale(HIGHLIGHT_SCALE) }
            photo.caption.setTextColor(Color.rgb(255, 214, 0))
        }
        link.show(photo.pose.translation - Vector3(0f, HEIGHT_M * HIGHLIGHT_SCALE / 2f, 0f), target, head ?: photo.pose.translation)
    }

    private fun unhighlight() {
        highlighted?.let { photos[it] }?.let {
            runCatching { it.panel.setScale(1f) }
            it.caption.setTextColor(Color.WHITE)
        }
        highlighted = null
        link.hide()
    }

    fun remove(id: Int) {
        if (highlighted == id) unhighlight()
        photos.remove(id)?.panel?.let { runCatching { it.parent = null } }
    }

    fun clear() {
        unhighlight()
        photos.values.forEach { runCatching { it.panel.parent = null } }
        photos.clear()
    }

    fun dispose() {
        clear()
        link.dispose()
    }

    companion object {
        /** provisional: 写真の大きさ（メートル）。16:9 の画像と1行の状態 */
        const val WIDTH_M = 0.16f
        const val HEIGHT_M = 0.115f

        /** provisional: 撮ったときの頭から見て、前 0.5m、上 0.15m に置く（視線をふさがないよう少し上） */
        val OFFSET = Vector3(0f, 0.15f, -0.5f)

        private const val HIGHLIGHT_SCALE = 1.8f

        /** 写真の姿勢: 頭の前に置き、表を頭の方へ向ける（撮ったときの向きのまま） */
        fun photoPose(head: Pose): Pose = head compose Pose(OFFSET, Quaternion.Identity)
    }
}
