package com.simeis512.arkatazuke.scan

import androidx.xr.arcore.ArDevice
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.Ray
import androidx.xr.runtime.math.Vector3

/**
 * AR のラベルを手で直す。
 *
 * - ポインターをラベルに合わせると、今の頭の位置からラベルへ向かう線の上で今の深度マップを探し、
 *   当たった所がラベルから離れていれば、そこに半透明の「ゴースト」を出す。
 *   そのままラベルをタップすると、ゴーストの位置へ移す。
 * - ラベルはドラッグでも動かせる。
 *
 * 2026-11-30 の実機スキャンで、方向は合っていて奥行きだけ手前に出ることがあった（暗い所や物が重なった所）。
 * あとから近くで見直したときの深度の方が確かなことが多いので、その深度で直せるようにする。
 */
class LabelAdjuster(
    private val session: Session,
    private val markers: ItemMarkers,
    private val depth: () -> DepthSnapshot?,
    private val move: (id: String, position: Vector3) -> Unit,
) : ItemMarkers.Listener {
    private val ghost = FloatingText.ghost(session)

    /** ゴーストを出している物と、その位置 */
    private var candidate: Pair<String, Vector3>? = null

    init {
        markers.listener = this
    }

    override fun onHover(id: String, entered: Boolean) {
        if (!entered) {
            if (candidate?.first == id) clearGhost()
            return
        }
        val label = markers.worldPosition(id) ?: return
        val head = runCatching { ArDevice.getInstance(session).state.value.devicePose }.getOrNull() ?: return
        val target = findSurface(head.translation, label, depth()) ?: return clearGhost()
        candidate = id to target
        ghost.show(ItemMarkers.facingPose(target + GHOST_LIFT, head.translation), "ここへ移す（タップ）")
    }

    override fun onTap(id: String) {
        val (cid, target) = candidate ?: return
        if (cid != id) return
        clearGhost()
        move(id, target)
    }

    override fun onDragged(id: String, position: Vector3) {
        clearGhost()
        move(id, position)
    }

    fun dispose() {
        ghost.dispose()
        if (markers.listener === this) markers.listener = null
    }

    private fun clearGhost() {
        candidate = null
        ghost.hide()
    }

    companion object {
        /** provisional: 深度で見つけた面がラベルからこれ以上離れていたらゴーストを出す（メートル） */
        const val MIN_DIFFERENCE_M = 0.15f

        /** ゴーストもラベルと同じだけ浮かせる */
        private val GHOST_LIFT = Vector3(0f, 0.08f, 0f)

        /**
         * head からラベル label へ向かう線の上で深度マップの面を探し、ラベルから MIN_DIFFERENCE_M 以上
         * 離れていればその点を返す。近ければ（今の位置で合っていれば）null。
         */
        fun findSurface(head: Vector3, label: Vector3, depth: DepthSnapshot?): Vector3? {
            depth ?: return null
            val toLabel = label - head
            val labelDistance = toLabel.length
            if (labelDistance < 1e-3f) return null
            val dir = toLabel / labelDistance
            val hit = depth.raycast(Ray(head, dir)) ?: return null
            if (kotlin.math.abs(hit - labelDistance) < MIN_DIFFERENCE_M) return null
            return head + dir * hit
        }
    }
}
