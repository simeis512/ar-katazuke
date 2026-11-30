package com.simeis512.arkatazuke.device

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.File

/**
 * Camera2 で外向きカメラから JPEG を1枚撮る。XREAL AURA で、システムのカメラアプリでなく
 * 自分のアプリから映像を取れるかを確かめるためのもの。
 * 結果はログ（タグ CameraCapture）と、アプリの外部ファイル領域の JPEG に残す。
 */
object CameraCapture {
    private const val TAG = "CameraCapture"

    class Result(val bitmap: Bitmap, val report: String)

    suspend fun captureOne(context: Context): Result {
        val started = System.currentTimeMillis()
        try {
            val (id, frame) = CameraStream.open(context).use { it.cameraId to it.nextFrame() }
            val elapsed = System.currentTimeMillis() - started
            val bytes = frame.jpeg
            val file = File(context.getExternalFilesDir(null), "capture_$id.jpg")
            file.writeBytes(bytes)
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: error("JPEG をデコードできませんでした（${bytes.size} バイト）")
            val luma = meanLuma(bmp)
            val report = "ID $id から ${bmp.width}x${bmp.height} を取得（${bytes.size / 1024} KB, " +
                "${elapsed} ms, ${frame.frameNumber}フレーム目, 平均輝度 ${"%.1f".format(luma)}/255）\n${frame.exposure}\n保存先: ${file.absolutePath}"
            Log.i(TAG, report)
            return Result(bmp, report)
        } catch (e: Throwable) {
            Log.e(TAG, "capture failed", e)
            throw e
        }
    }

    /** 真っ黒な画像が返っていないかを見るための平均輝度（間引いて計算） */
    fun meanLuma(bmp: Bitmap): Double {
        var sum = 0.0
        var n = 0
        val step = 16
        for (y in 0 until bmp.height step step) for (x in 0 until bmp.width step step) {
            val p = bmp.getPixel(x, y)
            sum += 0.299 * ((p shr 16) and 0xff) + 0.587 * ((p shr 8) and 0xff) + 0.114 * (p and 0xff)
            n++
        }
        return if (n == 0) 0.0 else sum / n
    }
}
