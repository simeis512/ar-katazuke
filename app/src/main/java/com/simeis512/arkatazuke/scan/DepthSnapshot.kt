package com.simeis512.arkatazuke.scan

import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Ray
import androidx.xr.runtime.math.Vector3
import kotlin.math.tan

/**
 * 撮影した瞬間の深度マップ（ARCore の Depth）と、それがどの視点から見たものか。
 *
 * AURA では左右の表示（RenderViewpoint）ごとに 320x320 の深度マップが取れる（2026-11-30 確認）。
 * 値は「その視点の像面からの距離（メートル）」。カメラ画像の枠から飛ばした光線をこのマップの上で進め、
 * 物の表面に当たる距離を求める。平面検出では分からない、服の山や袋のように床から盛り上がった物の奥行きに使う。
 */
class DepthSnapshot(
    val width: Int,
    val height: Int,
    /** 行優先、width x height。0 以下は「値なし」 */
    val depth: FloatArray,
    /** 深度マップの視点の姿勢（ARCore の空間） */
    val viewPose: Pose,
    /** 視野の端の角度（ラジアン）。左と下は負 */
    val angleLeft: Float,
    val angleRight: Float,
    val angleUp: Float,
    val angleDown: Float,
    /** 画素ごとの信頼度 0〜255（なければ null。そのときは全部使う） */
    val confidence: ByteArray? = null,
    /**
     * provisional: マップの0行目が上端か。AURA で未確認なので、実機のスキャン結果
     * （床に置いた物で平面ヒットと比べる）を見て確かめる。
     */
    val firstRowIsTop: Boolean = FIRST_ROW_IS_TOP,
) {
    private val tanL = tan(angleLeft)
    private val tanR = tan(angleRight)
    private val tanU = tan(angleUp)
    private val tanD = tan(angleDown)

    /** 視点の前方 z（メートル）にある点の、深度マップ上の値。範囲外や値なしは null */
    fun sample(point: Vector3): Pair<Float, Float>? {
        val q = viewPose.inverse.transformPoint(point)
        val z = -q.z
        if (z <= 0.05f) return null
        val tx = q.x / z
        val ty = q.y / z
        val u = (tx - tanL) / (tanR - tanL)
        val vFromTop = (tanU - ty) / (tanU - tanD)
        if (u !in 0f..1f || vFromTop !in 0f..1f) return null
        val col = (u * (width - 1)).toInt()
        val row = ((if (firstRowIsTop) vFromTop else 1f - vFromTop) * (height - 1)).toInt()
        val i = row * width + col
        val d = depth[i]
        if (d <= 0f || d.isNaN()) return null
        if (confidence != null && (confidence[i].toInt() and 0xff) < DepthConfidence.MIN_CONFIDENCE) return null
        return z to d
    }

    /**
     * 光線を少しずつ進め、深度マップの表面を初めて越えた距離を返す。
     * 当たらなければ null。
     */
    fun raycast(ray: Ray, maxDistance: Float = MAX_DISTANCE_M, step: Float = STEP_M): Float? {
        val dir = ray.direction.toNormalized()
        var t = MIN_DISTANCE_M
        while (t <= maxDistance) {
            val s = sample(ray.origin + dir * t)
            if (s != null && s.first >= s.second) return t
            t += step
        }
        return null
    }

    /**
     * 光線の上で「深度マップの面の手前から奥へ入る」所をすべて返す（光線の始点からの距離）。
     * 始点が物の陰（面より奥）にあっても使える。ラベルの奥行きを探し直すときに使う。
     */
    fun surfaceEntries(ray: Ray, maxDistance: Float = MAX_DISTANCE_M, step: Float = STEP_M): List<Float> {
        val dir = ray.direction.toNormalized()
        val entries = mutableListOf<Float>()
        var wasFree: Boolean? = null
        var t = 0f
        while (t <= maxDistance) {
            val s = sample(ray.origin + dir * t)
            if (s != null) {
                val free = s.first < s.second
                if (wasFree == true && !free) entries += t
                wasFree = free
            }
            t += step
        }
        return entries
    }

    companion object {
        const val FIRST_ROW_IS_TOP = true
        const val MIN_DISTANCE_M = 0.25f
        const val MAX_DISTANCE_M = 6f
        const val STEP_M = 0.02f
    }
}
