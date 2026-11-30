package com.simeis512.arkatazuke.scan

import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Ray
import androidx.xr.runtime.math.Vector3

/** ヒットテストの結果を、置き場所を決めるのに要る分だけにしたもの */
data class SurfaceHit(
    val distance: Float,
    val position: Vector3,
    /** FLOOR、TABLE、WALL など */
    val label: String,
    /** 上向きの水平面（床・机）なら true */
    val upwardFacing: Boolean,
)

data class Placed(val position: Vector3, val placement: Placement, val surface: String)

/**
 * 画像内の枠から、その物が部屋のどこにあるかを決める。
 *
 * 物はたいてい床や机の上に置かれているので、枠の中心より「下寄りの点」を通る光線を
 * 平面に当てる。当たらなければ枠の中心で試し、それでもだめなら決め打ちの距離に置く。
 * ヒットテストは引数で受け取るので、ARCore なしでテストできる。
 */
class ItemPlacer(
    private val camera: CameraModel,
    private val hitTest: (Ray) -> List<SurfaceHit>,
) {
    fun place(head: Pose, box2d: List<Int>): Placed {
        val (ymin, xmin, ymax, xmax) = box2d.map { it.toFloat() }
        val cx = (xmin + xmax) / 2f
        val lowY = ymax - (ymax - ymin) * BOTTOM_SAMPLE_RATIO
        val cy = (ymin + ymax) / 2f

        for (y in listOf(lowY, cy)) {
            val ray = camera.rayInWorldNormalized(head, cx, y)
            val hits = hitTest(ray).filter { it.distance in MIN_DISTANCE_M..MAX_DISTANCE_M }
            val best = hits.filter { it.upwardFacing }.minByOrNull { it.distance } ?: hits.minByOrNull { it.distance }
            if (best != null) return Placed(best.position, Placement.PLANE_HIT, best.label)
        }
        val ray = camera.rayInWorldNormalized(head, cx, cy)
        return Placed(ray.origin + ray.direction * FALLBACK_DISTANCE_M, Placement.ESTIMATED, "")
    }

    companion object {
        /** provisional: 枠の下端からこの割合だけ上の点を使う（物の接地点のあたり） */
        const val BOTTOM_SAMPLE_RATIO = 0.15f

        /** provisional: 平面が見つからないときに置く距離（メートル）。机くらいの距離 */
        const val FALLBACK_DISTANCE_M = 1.5f

        /** これより近い・遠いヒットは誤りとみなす（メートル） */
        const val MIN_DISTANCE_M = 0.2f
        const val MAX_DISTANCE_M = 8f
    }
}
