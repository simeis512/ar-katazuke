package com.simeis512.arkatazuke.scan

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.xr.arcore.ArDevice
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.Ray
import androidx.xr.runtime.math.Vector3
import kotlin.math.abs

/**
 * AR のラベルを手で直す。方向は合っていて奥行きだけずれることが多い（2026-11-30 の実機スキャン）ので、
 * どの操作も「頭からラベルへ向かう線」の上でだけ動かす。
 *
 * - ポインターをラベルに合わせると、その線の上で今の深度マップを探し、当たった面がラベルから
 *   離れていれば、そこに半透明の「ゴースト」と線を出す。ラベルかゴーストをタップするとそこへ移す。
 *   ポインターを離してもゴーストは少し残るので、ゴーストを直接タップしてもよい。
 * - ラベルをつかんで上下に動かすと、奥行きだけが変わる（上で奥へ、下で手前へ）。
 */
class LabelAdjuster(
    private val session: Session,
    private val markers: ItemMarkers,
    private val depth: () -> DepthSnapshot?,
    private val move: (id: String, position: Vector3) -> Unit,
) : ItemMarkers.Listener {
    private val ghost = FloatingText.ghost(session)
    private val line = RayLine(session)
    private val handler = Handler(Looper.getMainLooper())
    private val hideLater = Runnable { clearGhost() }

    /** ゴーストを出している物と、その位置 */
    private var candidate: Pair<String, Vector3>? = null

    /** ドラッグ中の物 */
    private class Drag(val id: String, val origin: Vector3, val start: Vector3, val startRay: Vector3, var current: Vector3)

    private var drag: Drag? = null

    init {
        markers.listener = this
        ghost.onClick = { candidate?.let { (id, _) -> onTap(id) } }
    }

    private fun head(): Vector3? =
        runCatching { ArDevice.getInstance(session).state.value.devicePose.translation }.getOrNull()

    override fun onHover(id: String, entered: Boolean) {
        Log.d(TAG, "hover $id $entered")
        if (!entered) {
            // すぐ消すとゴーストをタップしに行けないので、少し残す
            if (candidate?.first == id) {
                handler.removeCallbacks(hideLater)
                handler.postDelayed(hideLater, GHOST_LINGER_MS)
            }
            return
        }
        if (drag != null) return
        handler.removeCallbacks(hideLater)
        val label = markers.worldPosition(id) ?: return
        val head = head() ?: return
        val target = findSurface(head, label, depth()) ?: return clearGhost()
        candidate = id to target
        ghost.show(ItemMarkers.facingPose(target + LABEL_LIFT, head), "ここへ移す（タップ）")
        line.show(lineStart(head, target), target, head)
    }

    override fun onTap(id: String) {
        Log.d(TAG, "tap $id candidate=${candidate?.first}")
        val (cid, target) = candidate ?: return
        if (cid != id) return
        clearGhost()
        move(id, target)
    }

    override fun onDragStart(id: String, ray: Ray) {
        val label = markers.worldPosition(id) ?: return
        val head = head() ?: return
        clearGhost()
        drag = Drag(id, head, label, ray.direction.toNormalized(), label)
        line.show(lineStart(head, label), label, head)
    }

    override fun onDragUpdate(id: String, ray: Ray) {
        val d = drag?.takeIf { it.id == id } ?: return
        val delta = depthDelta(d.startRay, ray.direction.toNormalized())
        d.current = DepthAdjust.move(d.start, d.origin, delta)
        val head = head() ?: d.origin
        markers.placeLabelAt(id, d.current, head)
        // 線は、頭から元の位置を通って少し先まで出す（どちらへ動かせるか分かるように）
        val dir = (d.start - d.origin).toNormalized()
        val far = d.origin + dir * (maxOf(Vector3.distance(d.origin, d.current), Vector3.distance(d.origin, d.start)) + LINE_EXTRA_M)
        line.show(lineStart(d.origin, far), far, head)
    }

    override fun onDragEnd(id: String, ray: Ray) {
        val d = drag?.takeIf { it.id == id } ?: return
        drag = null
        line.hide()
        val turned = Vector3.angleBetween(d.startRay, ray.direction.toNormalized())
        Log.d(TAG, "drag end $id turned=$turned moved=${Vector3.distance(d.start, d.current)}")
        // ほとんど動かしていなければタップとみなす（つかむ操作でクリックが届かないことがあるため）
        if (turned < TAP_MAX_TURN_DEG) {
            markers.placeLabelAt(id, d.start, head() ?: d.origin)
            onTap(id)
            return
        }
        move(id, d.current)
    }

    fun dispose() {
        handler.removeCallbacks(hideLater)
        ghost.dispose()
        line.dispose()
        if (markers.listener === this) markers.listener = null
    }

    private fun clearGhost() {
        handler.removeCallbacks(hideLater)
        candidate = null
        ghost.hide()
        if (drag == null) line.hide()
    }

    companion object {
        private const val TAG = "LabelAdjuster"

        /** provisional: 深度で見つけた面がラベルからこれ以上離れていたらゴーストを出す（メートル） */
        const val MIN_DIFFERENCE_M = 0.15f

        /** provisional: ポインターを離してからゴーストを消すまで（ミリ秒） */
        const val GHOST_LINGER_MS = 2_500L

        /** provisional: ポインターを上へ1（方向ベクトルの y が 1 増える）動かすと、これだけ奥へ（メートル） */
        const val DRAG_GAIN_M = 4f

        /** これより向きが変わらなければドラッグではなくタップ（度） */
        const val TAP_MAX_TURN_DEG = 1.5f

        private const val LINE_EXTRA_M = 0.5f
        private val LABEL_LIFT = Vector3(0f, 0.08f, 0f)

        /** 線は目の少し下から出す（目の位置からだと見えないため） */
        fun lineStart(head: Vector3, target: Vector3): Vector3 {
            val dir = (target - head).toNormalized()
            return head + dir * 0.3f + Vector3(0f, -0.1f, 0f)
        }

        /** ポインターの上下の動きを奥行きの変化に変える（上へ動かすと奥へ） */
        fun depthDelta(startDir: Vector3, currentDir: Vector3): Float = (currentDir.y - startDir.y) * DRAG_GAIN_M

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
            if (abs(hit - labelDistance) < MIN_DIFFERENCE_M) return null
            return head + dir * hit
        }
    }
}
