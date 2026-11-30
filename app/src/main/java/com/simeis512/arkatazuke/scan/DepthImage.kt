package com.simeis512.arkatazuke.scan

import android.graphics.Bitmap
import android.graphics.Color
import java.nio.FloatBuffer

/** 深度マップを色つきの画像にする（近い=赤、遠い=青）。マッピングの様子をパネルで見せる用 */
object DepthImage {
    /** provisional: 色を付ける距離の範囲（メートル） */
    private const val NEAR_M = 0.3f
    private const val FAR_M = 4f

    fun toBitmap(width: Int, height: Int, depth: FloatBuffer, step: Int = 2): Bitmap {
        val w = width / step
        val h = height / step
        val pixels = IntArray(w * h)
        val hsv = FloatArray(3)
        hsv[1] = 0.9f
        hsv[2] = 1f
        for (y in 0 until h) for (x in 0 until w) {
            val d = depth.get(y * step * width + x * step)
            pixels[y * w + x] = if (d <= 0f || d.isNaN()) Color.BLACK else {
                val t = ((d - NEAR_M) / (FAR_M - NEAR_M)).coerceIn(0f, 1f)
                hsv[0] = t * 240f
                Color.HSVToColor(hsv)
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }
}
