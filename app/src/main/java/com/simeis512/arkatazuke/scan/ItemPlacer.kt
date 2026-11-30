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

data class Placed(
    val position: Vector3,
    val placement: Placement,
    val surface: String,
    /** 調査用: 平面ヒットと深度ヒットの距離（メートル、なければ null） */
    val planeDistance: Float? = null,
    val depthDistance: Float? = null,
)

/**
 * 画像内の枠から、その物が部屋のどこにあるかを決める。
 *
 * 物はたいてい床や机の上に置かれているので、枠の中心より「下寄りの点」を通る光線を使う。
 * 1. 深度マップで物の表面に当たり、それが平面より手前なら深度の位置（服の山や袋など、盛り上がった物）
 * 2. そうでなければ平面へのヒット
 * 3. 下寄りの点でだめなら枠の中心で同じことを試す
 * 4. それでもだめなら、床の高さの無限平面に当てる。床より上を向いていれば決め打ちの距離に置く
 * ヒットテストと深度は引数で受け取るので、ARCore なしでテストできる。
 */
class ItemPlacer(
    private val camera: CameraModel,
    private val hitTest: (Ray) -> List<SurfaceHit>,
    private val depthHit: (Ray) -> Float? = { null },
    /** 床の高さ（y、メートル）。分からなければ null */
    private val floorY: Float? = null,
) {
    fun place(head: Pose, box2d: List<Int>): Placed {
        val (ymin, xmin, ymax, xmax) = box2d.map { it.toFloat() }
        val cx = (xmin + xmax) / 2f
        val lowY = ymax - (ymax - ymin) * BOTTOM_SAMPLE_RATIO
        val cy = (ymin + ymax) / 2f

        for (y in listOf(lowY, cy)) {
            val ray = camera.rayInWorldNormalized(head, cx, y)
            val hits = hitTest(ray).filter { it.distance in MIN_DISTANCE_M..MAX_DISTANCE_M }
            val plane = hits.filter { it.upwardFacing }.minByOrNull { it.distance } ?: hits.minByOrNull { it.distance }
            val depth = depthHit(ray)?.takeIf { it in MIN_DISTANCE_M..MAX_DISTANCE_M }
            if (depth != null && (plane == null || depth < plane.distance - DEPTH_IN_FRONT_MARGIN_M)) {
                val dir = ray.direction.toNormalized()
                return Placed(ray.origin + dir * depth, Placement.DEPTH_HIT, plane?.label ?: "", plane?.distance, depth)
            }
            if (plane != null) return Placed(plane.position, Placement.PLANE_HIT, plane.label, plane.distance, depth)
        }
        val low = camera.rayInWorldNormalized(head, cx, lowY)
        val dir = low.direction.toNormalized()
        if (floorY != null && dir.y < -0.05f) {
            val t = (floorY - low.origin.y) / dir.y
            if (t in MIN_DISTANCE_M..MAX_DISTANCE_M) {
                return Placed(low.origin + dir * t, Placement.ESTIMATED, "FLOOR")
            }
        }
        val ray = camera.rayInWorldNormalized(head, cx, cy)
        return Placed(ray.origin + ray.direction.toNormalized() * FALLBACK_DISTANCE_M, Placement.ESTIMATED, "")
    }

    companion object {
        /** provisional: 枠の下端からこの割合だけ上の点を使う（物の接地点のあたり） */
        const val BOTTOM_SAMPLE_RATIO = 0.15f

        /** provisional: 平面が見つからないときに置く距離（メートル）。机くらいの距離 */
        const val FALLBACK_DISTANCE_M = 1.5f

        /** provisional: 深度ヒットが平面ヒットよりこれだけ手前なら、深度の方を物の位置とみなす（メートル） */
        const val DEPTH_IN_FRONT_MARGIN_M = 0.1f

        /** これより近い・遠いヒットは誤りとみなす（メートル） */
        const val MIN_DISTANCE_M = 0.2f
        const val MAX_DISTANCE_M = 8f
    }
}
