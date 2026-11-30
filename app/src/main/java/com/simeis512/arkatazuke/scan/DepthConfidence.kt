package com.simeis512.arkatazuke.scan

import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * 深度マップの信頼度（画素ごとに 0〜255、255 が最も確か）の扱い。
 * 「今見ている方向の深度がどれくらい確かか」を見て、撮影のカウントダウンを始めるかどうかを決める。
 */
object DepthConfidence {
    /** provisional: この値以上の画素を「確か」とみなす。実機の値の分布を見て調整する */
    const val MIN_CONFIDENCE = 128

    /** provisional: 視野の中央部のうち、確かな画素がこの割合以上なら撮影してよい */
    const val READY_FRACTION = 0.6f

    /** provisional: 中央部とみなす範囲（縦横それぞれの割合）。端は信頼度が下がりやすいので見ない */
    const val CENTER_RATIO = 0.6f

    /**
     * 中央部のうち、信頼度が MIN_CONFIDENCE 以上の画素の割合（0〜1）。
     * get(i) は i 番目（行優先）の画素の信頼度 0〜255 を返す。step ごとに間引いて数える。
     */
    fun confidentFraction(width: Int, height: Int, step: Int = 4, get: (Int) -> Int): Float {
        val x0 = (width * (1 - CENTER_RATIO) / 2).roundToInt()
        val y0 = (height * (1 - CENTER_RATIO) / 2).roundToInt()
        val x1 = width - x0
        val y1 = height - y0
        var ok = 0
        var n = 0
        for (y in y0 until y1 step step) for (x in x0 until x1 step step) {
            if (get(y * width + x) >= MIN_CONFIDENCE) ok++
            n++
        }
        return if (n == 0) 0f else ok.toFloat() / n
    }

    fun confidentFraction(width: Int, height: Int, buffer: ByteBuffer): Float =
        confidentFraction(width, height) { buffer.get(it).toInt() and 0xff }

    /** 信頼度の分布の要約（ログ用）: 最小・中央値・最大・平均 */
    fun summary(width: Int, height: Int, buffer: ByteBuffer): String {
        val values = IntArray((width / 4) * (height / 4))
        var i = 0
        for (y in 0 until height step 4) for (x in 0 until width step 4) {
            if (i < values.size) values[i++] = buffer.get(y * width + x).toInt() and 0xff
        }
        val v = values.copyOf(i).sorted()
        if (v.isEmpty()) return "なし"
        return "最小 ${v.first()} 中央 ${v[v.size / 2]} 最大 ${v.last()} 平均 ${v.average().toInt()}"
    }
}
