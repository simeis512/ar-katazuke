package com.simeis512.arkatazuke.scan

import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import kotlin.math.atan2

/**
 * 前回の ARCore の空間から今の空間への変換を、同じ点の組（物の保存した座標と、アンカーから求めた今の座標）から求める。
 * ARCore の空間は y が重力の上向きにそろっているので、y 軸まわりの回転と平行移動だけを当てはめる。
 * 物の座標はアンカーから直せるが、撮影したときの頭の姿勢（写真を置く場所）はアンカーがないので、この変換で直す。
 */
object FrameAlign {
    /** old を new に重ねる変換（new ≈ result.rotation * old + result.translation）。組がなければ null */
    fun fit(old: List<Vector3>, new: List<Vector3>): Pose? {
        val n = minOf(old.size, new.size)
        if (n == 0) return null
        val co = old.take(n).fold(Vector3.Zero) { a, v -> a + v } / n.toFloat()
        val cn = new.take(n).fold(Vector3.Zero) { a, v -> a + v } / n.toFloat()
        // y 軸まわりに角度 a 回すと (x, z) → (x cos a + z sin a, -x sin a + z cos a)。
        // 重心を引いた old (x, z) と new (x', z') について、誤差の二乗和を最小にする a は
        // atan2(Σ(z·x' - x·z'), Σ(x·x' + z·z'))
        var sin = 0.0
        var cos = 0.0
        for (i in 0 until n) {
            val o = old[i] - co
            val w = new[i] - cn
            cos += o.x * w.x + o.z * w.z
            sin += o.z * w.x - o.x * w.z
        }
        val angle = if (n < 2 || (sin == 0.0 && cos == 0.0)) 0f else Math.toDegrees(atan2(sin, cos)).toFloat()
        val rotation = Quaternion.fromAxisAngle(Vector3.Up, angle)
        return Pose(cn - rotation * co, rotation)
    }

    fun apply(t: Pose, p: Vector3): Vector3 = t.rotation * p + t.translation
}
