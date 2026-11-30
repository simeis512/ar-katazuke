package com.simeis512.arkatazuke.scan

import androidx.xr.runtime.math.Vector3

/**
 * 見回している間に「どの瞬間を撮るか」を決める。
 * 頭がしばらく止まっていて、これまで撮ったどの向きからも十分離れていたら撮る。
 * 時刻と向きを与えて呼ぶだけの純粋なロジック（テストしやすいように Android に依存しない）。
 */
class KeyframePolicy(
    /** provisional: これまでの撮影方向からこれだけ離れたら新しく撮る（度）。カメラの水平画角約67度の半分ほど */
    private val minAngleDeg: Float = 30f,
    /** provisional: 頭が止まっているとみなす角速度（度/秒） */
    private val maxStillSpeedDegPerSec: Float = 12f,
    /** provisional: 止まっている状態がこれだけ続いたら撮る（ミリ秒） */
    private val stillDurationMs: Long = 600,
    /** provisional: 1回のスキャンで撮る上限（Gemini の呼び出し回数を抑える） */
    val maxKeyframes: Int = 16,
) {
    private val taken = mutableListOf<Vector3>()
    private var lastForward: Vector3? = null
    private var lastTimeMs = 0L
    private var stillSinceMs: Long? = null

    val count: Int get() = taken.size

    /** 直近の頭の角速度（度/秒） */
    var lastSpeedDegPerSec: Float = 0f
        private set

    /** 頭が止まっているとみなせるか（直近の角速度で判断） */
    val isStill: Boolean get() = lastSpeedDegPerSec <= maxStillSpeedDegPerSec

    /** 頭の正面方向 forward（長さ1）を時刻 nowMs に観測した。撮るべきなら true */
    fun update(nowMs: Long, forward: Vector3): Boolean {
        val prev = lastForward
        val dt = nowMs - lastTimeMs
        lastForward = forward
        lastTimeMs = nowMs
        if (prev == null || dt <= 0) {
            stillSinceMs = null
            return false
        }
        val speed = Vector3.angleBetween(prev, forward) / (dt / 1000f)
        lastSpeedDegPerSec = speed
        if (speed > maxStillSpeedDegPerSec) {
            stillSinceMs = null
            return false
        }
        val since = stillSinceMs ?: nowMs.also { stillSinceMs = it }
        if (nowMs - since < stillDurationMs) return false
        if (taken.size >= maxKeyframes) return false
        return taken.none { Vector3.angleBetween(it, forward) < minAngleDeg }
    }

    /** 撮った向きを記録する（update が true を返して実際に撮れたら呼ぶ） */
    fun markTaken(forward: Vector3) {
        taken += forward
        stillSinceMs = null
    }

    fun reset() {
        taken.clear()
        lastForward = null
        stillSinceMs = null
    }
}
