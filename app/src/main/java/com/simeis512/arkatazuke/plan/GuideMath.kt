package com.simeis512.arkatazuke.plan

import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Vector3
import kotlin.math.atan2

/** ガイドの矢印の計算（ARCore なしでテストできるよう、姿勢と位置だけを受け取る） */
object GuideMath {
    /**
     * provisional: 目標がこの角度（視線から）より内側なら見えているとみなし、矢印を出さない（度）。
     * AURA の表示は左右 ±29.6° 上下 ±18.3°（docs/step2-room-scan.md）。上下に収まる角度にした。
     */
    const val VISIBLE_DEG = 16f

    /** 頭から見た目標の向き（頭の座標系、前が -Z）。目標が頭と同じ位置なら null */
    fun localDirection(head: Pose, target: Vector3): Vector3? {
        val d = target - head.translation
        if (d.length < 1e-4f) return null
        return (head.rotation.inverse * d).toNormalized()
    }

    /** 視線と目標の向きの角度（度） */
    fun offAxisDeg(head: Pose, target: Vector3): Float? =
        localDirection(head, target)?.let { Vector3.angleBetween(it, Vector3.Forward) }

    /**
     * 視界の中で矢印を向ける角度（度、0 = 右、90 = 上、反時計回り）。目標が見えていれば null。
     * 真後ろにあって左右上下が決まらないときは右を指す。
     */
    fun arrowAngleDeg(head: Pose, target: Vector3): Float? {
        val local = localDirection(head, target) ?: return null
        if (Vector3.angleBetween(local, Vector3.Forward) <= VISIBLE_DEG) return null
        if (local.x * local.x + local.y * local.y < 1e-6f) return 0f
        return Math.toDegrees(atan2(local.y.toDouble(), local.x.toDouble())).toFloat()
    }

    /** 床の上での距離（高さの差を除く、メートル） */
    fun horizontalDistance(a: Vector3, b: Vector3): Float = Vector3(a.x - b.x, 0f, a.z - b.z).length
}
