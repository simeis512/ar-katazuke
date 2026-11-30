package com.simeis512.arkatazuke.scan

import androidx.xr.runtime.math.Ray
import androidx.xr.runtime.math.Vector3

/**
 * ラベルを奥行きの軸の上でドラッグしたときの動かし方（start からの距離、奥が +）。
 *
 * 2026-12-01 の実機で「大きく動かそうとすると手前や奥に飛ぶ」ことがあった。原因は次の3つ。
 * - ポインターが軸と平行に近づくと、光線に一番近い軸上の点が急に遠くへ行く（分母が 0 に近づく）
 * - 軸との角度でやり方（手に追従 / 手の押し引き）を毎回選んでいたので、境目で値が跳ぶ
 * - つかんだ点とラベルの点のずれの分、つかんだ瞬間に動く
 * そこで、やり方はつかんだときに決めて変えず、つかんだときからの差だけを使い、
 * 平行に近いときは止め、動ける範囲と1回の更新で動く量に上限を付ける。
 */
class DragTracker(
    private val start: Vector3,
    private val axis: Vector3,
    private val startRay: Ray,
) {
    /** 手に追従するやり方か（false なら手の押し引きで動かす） */
    val follow: Boolean = isCrossing(startRay, axis, FOLLOW_MIN_DEG)

    private val base = if (follow) LabelAdjuster.closestOnAxis(start, axis, startRay) else 0f

    /** 今のドラッグ量 */
    var offset = 0f
        private set

    fun update(ray: Ray): Float {
        val target = if (follow) {
            if (!isCrossing(ray, axis, HOLD_BELOW_DEG)) return offset
            LabelAdjuster.closestOnAxis(start, axis, ray) - base
        } else {
            ((ray.origin - startRay.origin) dot axis) * PUSH_GAIN
        }
        val clamped = target.coerceIn(-MAX_TOWARD_M, MAX_AWAY_M)
        offset += (clamped - offset).coerceIn(-MAX_STEP_M, MAX_STEP_M)
        return offset
    }

    companion object {
        /** provisional: つかんだときのポインターが軸とこれ以上交わっていれば手に追従する（度） */
        const val FOLLOW_MIN_DEG = 25f

        /** provisional: 手に追従中、ポインターが軸とこれより平行に近づいたら止める（度） */
        const val HOLD_BELOW_DEG = 12f

        /** provisional: 手を前後に動かした距離の何倍、奥行きを動かすか */
        const val PUSH_GAIN = 3f

        /** provisional: 1回のドラッグで動かせる範囲（手前・奥、メートル） */
        const val MAX_TOWARD_M = 1.5f
        const val MAX_AWAY_M = 2.5f

        /** provisional: 1回の更新で動く量の上限（メートル）。光線が一瞬おかしくなっても跳ばない */
        const val MAX_STEP_M = 0.08f

        private fun isCrossing(ray: Ray, axis: Vector3, minDeg: Float): Boolean {
            val angle = Vector3.angleBetween(ray.direction, axis)
            return angle > minDeg && angle < 180f - minDeg
        }
    }
}
