package com.simeis512.arkatazuke.scan

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView
import androidx.xr.arcore.Anchor
import androidx.xr.arcore.AnchorCreateSuccess
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.FloatSize2d
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.AnchorSpace
import androidx.xr.scenecore.PanelEntity

/**
 * 見つけた物の場所に、名前を書いた小さなラベルを AR で浮かべる。
 * ラベルはアンカーに付けるので、頭を動かしても部屋の同じ場所に留まる。
 * スキャン結果が正しい位置に出ているかを目で確かめるためのもの（ステップ3の AR ガイドの土台）。
 */
class ItemMarkers(private val session: Session, private val onError: (String) -> Unit = { Log.w(TAG, it) }) {
    private class Marker(val anchor: Anchor, val space: AnchorSpace, val panel: PanelEntity, val view: TextView)

    private val markers = mutableMapOf<String, Marker>()

    /** 物の位置にラベルを出す（すでにあれば作り直す）。作ったアンカーを返す */
    fun show(item: MappedItem, headPosition: Vector3): Anchor? {
        remove(item.id)
        val result = runCatching { Anchor.create(session, facingPose(item.position, headPosition)) }
        val anchor = (result.getOrNull() as? AnchorCreateSuccess)?.anchor
        if (anchor == null) {
            val why = result.exceptionOrNull()?.toString() ?: result.getOrNull()?.javaClass?.simpleName
            onError("「${item.name}」のアンカーを作れません: $why（アンカー ${markers.size} 個）")
            return null
        }
        attach(item, anchor)
        return anchor
    }

    /** 保存してあったアンカーにラベルを付け直す（前回のマップを開いたとき） */
    fun attach(item: MappedItem, anchor: Anchor) {
        remove(item.id)
        runCatching {
            val space = AnchorSpace.create(session, anchor)
            val view = labelView(item)
            val panel = PanelEntity.create(
                session = session,
                view = view,
                dimensions = FloatSize2d(LABEL_WIDTH_M, LABEL_HEIGHT_M),
                name = "marker-${item.id}",
                pose = Pose(Vector3(0f, LABEL_LIFT_M, 0f)),
                parent = space,
            )
            markers[item.id] = Marker(anchor, space, panel, view)
        }.onFailure {
            onError("「${item.name}」のラベルを出せません: $it")
            anchor.detach()
        }
    }

    fun anchorOf(id: String): Anchor? = markers[id]?.anchor

    fun remove(id: String) {
        markers.remove(id)?.let {
            it.panel.dispose()
            it.space.dispose()
            it.anchor.detach()
        }
    }

    fun clear() {
        markers.keys.toList().forEach(::remove)
    }

    private fun labelView(item: MappedItem): TextView {
        val context = session.context
        return TextView(context).apply {
            text = "${item.priority}. ${item.name}" + if (item.placement == Placement.ESTIMATED) "（位置は推定）" else ""
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = 24f
                setColor(
                    when (item.priority) {
                        1 -> Color.argb(230, 200, 40, 40)
                        2 -> Color.argb(230, 200, 120, 20)
                        else -> Color.argb(230, 40, 110, 200)
                    }
                )
            }
        }
    }

    companion object {
        private const val TAG = "ItemMarkers"
        private const val LABEL_WIDTH_M = 0.24f
        private const val LABEL_HEIGHT_M = 0.06f

        /** ラベルを物の少し上に浮かせる（メートル） */
        private const val LABEL_LIFT_M = 0.08f

        /** position に置き、水平方向に頭の方を向く姿勢（パネルの表 +Z を頭へ向ける） */
        fun facingPose(position: Vector3, headPosition: Vector3): Pose {
            val toHead = (headPosition - position).copy(y = 0f)
            val rotation = if (toHead.lengthSquared < 1e-6f) Quaternion.Identity
            else Quaternion.fromLookTowards(toHead.toNormalized(), Vector3.Up)
            return Pose(position, rotation)
        }
    }
}
