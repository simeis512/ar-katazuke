package com.simeis512.arkatazuke.scan

import android.graphics.Bitmap
import android.graphics.Color
import java.nio.FloatBuffer

/** 深度マップを色つきの画像にする（近い=赤、遠い=青）。マッピングの様子をパネルで見せる用 */
object DepthImage {
    /** provisional: 色を付ける距離の範囲（メートル） */
    private const val NEAR_M = 0.3f
    private const val FAR_M = 4f

    /** confidence があれば、信頼度の低い画素を暗くする */
    fun toBitmap(width: Int, height: Int, depth: FloatBuffer, confidence: java.nio.ByteBuffer? = null, step: Int = 2): Bitmap {
        val w = width / step
        val h = height / step
        val pixels = IntArray(w * h)
        val hsv = FloatArray(3)
        hsv[1] = 0.9f
        hsv[2] = 1f
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * step * width + x * step
            val d = depth.get(i)
            pixels[y * w + x] = if (d <= 0f || d.isNaN()) Color.BLACK else {
                val t = ((d - NEAR_M) / (FAR_M - NEAR_M)).coerceIn(0f, 1f)
                hsv[0] = t * 240f
                val c = confidence?.let { it.get(i).toInt() and 0xff } ?: 255
                hsv[2] = if (c >= DepthConfidence.MIN_CONFIDENCE) 1f else 0.3f
                Color.HSVToColor(hsv)
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }
}
