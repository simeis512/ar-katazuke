package com.simeis512.arkatazuke.scan

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.xr.arcore.ArDevice
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Ray
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.scene
import kotlin.math.abs

/**
 * AR のラベルを手で直す。
 *
 * Gemini の枠から決めた「写真の中のどこに見えたか」は正しいものとして扱い、奥行きだけを直す。
 * ラベルは撮ったときの頭の方を向いているので、ラベルの面に垂直な線（奥行きの軸）の上でだけ動かす。
 *
 * - ポインターをラベルに合わせると、軸の上で今の深度マップを探し、面に入る所がラベルから離れていれば
 *   そこに半透明の「ゴースト」と軸の線を出す。ラベルかゴーストをタップするとそこへ移す。
 * - ラベルをつかむと、手（ポインター）の動きに合わせて軸の上だけを動く。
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

    /** ドラッグ中の物。axis は奥行きの軸（start を通る）、startRay はつかんだときのポインター */
    private class Drag(val id: String, val start: Vector3, val axis: Vector3, val startRay: Ray, var current: Vector3)

    private var drag: Drag? = null

    init {
        markers.listener = this
        ghost.onClick = { candidate?.let { (id, _) -> onTap(id) } }
    }

    private fun head(): Vector3? =
        runCatching { ArDevice.getInstance(session).state.value.devicePose.translation }.getOrNull()

    override fun onHover(id: String, entered: Boolean) {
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
        val pose = markers.worldPose(id) ?: return
        val axis = axisOf(pose)
        val target = findSurface(pose.translation, axis, depth()) ?: return clearGhost()
        candidate = id to target
        ghost.show(Pose(target + LABEL_LIFT, pose.rotation), "ここへ移す（タップ）")
        showAxis(pose.translation, axis, listOf(pose.translation, target))
    }

    override fun onTap(id: String) {
        Log.d(TAG, "tap $id candidate=${candidate?.first}")
        val (cid, target) = candidate ?: return
        if (cid != id) return
        clearGhost()
        move(id, target)
    }

    override fun onDragStart(id: String, ray: Ray) {
        val pose = markers.worldPose(id) ?: return
        clearGhost()
        val r = toPerception(ray)
        drag = Drag(id, pose.translation, axisOf(pose), r, pose.translation)
        showAxis(pose.translation, drag!!.axis, listOf(pose.translation))
        Log.d(TAG, "drag start $id label=${pose.translation} ray=$r raw=$ray")
    }

    override fun onDragUpdate(id: String, ray: Ray) {
        val d = drag?.takeIf { it.id == id } ?: return
        val r = toPerception(ray)
        val t = dragOffset(d.start, d.axis, d.startRay, r)
        val minT = (head()?.let { h -> (h - d.start) dot d.axis } ?: -10f) + MIN_FROM_HEAD_M
        d.current = d.start + d.axis * maxOf(t, minT)
        markers.placeLabelAt(id, d.current)
        showAxis(d.start, d.axis, listOf(d.start, d.current))
    }

    override fun onDragEnd(id: String, ray: Ray) {
        val d = drag?.takeIf { it.id == id } ?: return
        drag = null
        line.hide()
        val turned = Vector3.angleBetween(d.startRay.direction, toPerception(ray).direction)
        val moved = Vector3.distance(d.start, d.current)
        Log.d(TAG, "drag end $id turned=$turned moved=$moved")
        // ほとんど動かしていなければタップとみなす（つかむ操作でクリックが届かないことがあるため）
        if (turned < TAP_MAX_TURN_DEG && moved < TAP_MAX_MOVE_M) {
            markers.placeLabelAt(id, d.start)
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

    /** 奥行きの軸を、points を含むように前後に少し伸ばして線で見せる */
    private fun showAxis(origin: Vector3, axis: Vector3, points: List<Vector3>) {
        val ts = points.map { (it - origin) dot axis }
        val from = origin + axis * ((ts.minOrNull() ?: 0f) - AXIS_EXTRA_M)
        val to = origin + axis * ((ts.maxOrNull() ?: 0f) + AXIS_EXTRA_M)
        line.show(from, to, head() ?: (origin - axis))
    }

    /** ポインターの光線はアプリの空間で届くので、ARCore の空間に直す */
    private fun toPerception(ray: Ray): Ray {
        val scene = session.scene
        return runCatching {
            Ray(
                scene.activitySpace.transformPositionTo(ray.origin, scene.perceptionSpace),
                scene.activitySpace.transformDirectionTo(ray.direction, scene.perceptionSpace).toNormalized(),
            )
        }.getOrDefault(ray)
    }

    companion object {
        private const val TAG = "LabelAdjuster"

        /** provisional: 深度で見つけた面がラベルからこれ以上離れていたらゴーストを出す（メートル） */
        const val MIN_DIFFERENCE_M = 0.15f

        /** provisional: ゴーストを探す範囲（ラベルの手前・奥、メートル） */
        const val SEARCH_BEFORE_M = 1.5f
        const val SEARCH_AFTER_M = 2.5f

        /** provisional: ポインターを離してからゴーストを消すまで（ミリ秒） */
        const val GHOST_LINGER_MS = 2_500L

        /** provisional: ポインターが軸とこの角度より平行に近いときは、手を前後に動かした分で奥行きを変える（度） */
        const val PARALLEL_LIMIT_DEG = 15f

        /** provisional: 手を前後に動かした距離の何倍、奥行きを動かすか */
        const val PUSH_GAIN = 3f

        /** これより向きも位置も変わらなければドラッグではなくタップ */
        const val TAP_MAX_TURN_DEG = 1.5f
        const val TAP_MAX_MOVE_M = 0.03f

        /** 頭にこれより近くへは動かさない（メートル） */
        const val MIN_FROM_HEAD_M = 0.25f

        private const val AXIS_EXTRA_M = 0.4f
        private val LABEL_LIFT = Vector3(0f, 0.08f, 0f)

        /** 奥行きの軸: ラベルの面に垂直で、撮った人から遠ざかる向き（ラベルの -Z） */
        fun axisOf(labelPose: Pose): Vector3 = (labelPose.rotation * Vector3.Forward).toNormalized()

        /**
         * 軸の上でのドラッグ量（start からの距離、奥が +）。
         * ポインターが軸と十分に交差する向きなら、ポインターの光線に一番近い軸上の点に合わせる（手に追従）。
         * 軸とほぼ平行（撮った位置から見ている）なら、手を前後に動かした分だけ動かす。
         */
        fun dragOffset(start: Vector3, axis: Vector3, startRay: Ray, ray: Ray): Float {
            val angle = Vector3.angleBetween(ray.direction, axis)
            return if (angle > PARALLEL_LIMIT_DEG && angle < 180f - PARALLEL_LIMIT_DEG) {
                closestOnAxis(start, axis, ray)
            } else {
                ((ray.origin - startRay.origin) dot axis) * PUSH_GAIN
            }
        }

        /** 軸（origin + axis * t）のうち、光線に一番近い点の t */
        fun closestOnAxis(origin: Vector3, axis: Vector3, ray: Ray): Float {
            val d = ray.direction.toNormalized()
            val w = origin - ray.origin
            val b = axis dot d
            val denom = 1f - b * b
            if (denom < 1e-6f) return 0f
            return (b * (d dot w) - (axis dot w)) / denom
        }

        /**
         * ラベル（label）の奥行きの軸の上で深度マップの面を探し、ラベルに一番近い「面に入る所」が
         * MIN_DIFFERENCE_M 以上離れていればその点を返す。近ければ（今の位置で合っていれば）null。
         */
        fun findSurface(label: Vector3, axis: Vector3, depth: DepthSnapshot?): Vector3? {
            depth ?: return null
            val origin = label - axis * SEARCH_BEFORE_M
            val entries = depth.surfaceEntries(Ray(origin, axis), SEARCH_BEFORE_M + SEARCH_AFTER_M)
            val nearest = entries.minByOrNull { abs(it - SEARCH_BEFORE_M) } ?: return null
            if (abs(nearest - SEARCH_BEFORE_M) < MIN_DIFFERENCE_M) return null
            return origin + axis * nearest
        }
    }
}
