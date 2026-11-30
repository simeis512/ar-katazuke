package com.simeis512.arkatazuke.scan

import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Ray
import androidx.xr.runtime.math.Vector3
import kotlin.math.atan
import kotlin.math.tan

/**
 * 外向きカメラのピンホールモデル。画像の点を、頭の位置から伸びる3Dの光線に戻すのに使う。
 *
 * カメラ座標は ARCore と同じく x 右、y 上、-z 前。画像座標は左上が原点で u 右、v 下。
 */
data class CameraModel(
    val width: Int,
    val height: Int,
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
    /** 頭（ArDevice の姿勢）から見たカメラの位置と向き */
    val headToCamera: Pose = Pose.Identity,
) {
    val horizontalFovDeg: Float get() = Math.toDegrees(2.0 * atan(width / (2.0 * fx))).toFloat()

    /** 画像の点 (u, v) を通る向き（カメラ座標、長さ1） */
    fun directionInCamera(u: Float, v: Float): Vector3 =
        Vector3((u - cx) / fx, -(v - cy) / fy, -1f).toNormalized()

    /** 画像の点 (u, v) を通る光線（ARCore の空間）。head は撮影時の頭の姿勢 */
    fun rayInWorld(head: Pose, u: Float, v: Float): Ray {
        val camera = head compose headToCamera
        return Ray(camera.translation, camera.rotation * directionInCamera(u, v))
    }

    /** 0〜1000 の正規化座標（Gemini の box_2d と同じ）から光線を作る */
    fun rayInWorldNormalized(head: Pose, x1000: Float, y1000: Float): Ray =
        rayInWorld(head, x1000 / 1000f * width, y1000 / 1000f * height)

    companion object {
        /**
         * AURA の外向きカメラ（ID 0）は LENS_INTRINSIC_CALIBRATION を返さないので、
         * 焦点距離とセンサーの物理サイズから見積もる。出力は横幅いっぱいを使っていると仮定する。
         * provisional: 2026-11-30 の実機ログ（焦点距離 2.4mm、センサー 3.2x2.4mm、1920x1080）からの推定。
         * 実機でマーカーのずれを見て直す。
         */
        fun fromPhysical(
            width: Int,
            height: Int,
            focalLengthMm: Float,
            sensorWidthMm: Float,
            headToCamera: Pose = HEAD_TO_CAMERA,
        ): CameraModel {
            val f = focalLengthMm / sensorWidthMm * width
            return CameraModel(width, height, f, f, width / 2f, height / 2f, headToCamera)
        }

        /** 内部パラメータ [fx, fy, cx, cy, s] があればそれを使う */
        fun fromIntrinsics(width: Int, height: Int, intrinsics: FloatArray, headToCamera: Pose = HEAD_TO_CAMERA) =
            CameraModel(width, height, intrinsics[0], intrinsics[1], intrinsics[2], intrinsics[3], headToCamera)

        /** 何も分からないときの仮の値（水平画角 70 度） */
        fun fallback(width: Int, height: Int): CameraModel {
            val f = (width / 2f) / tan(Math.toRadians(DEFAULT_HFOV_DEG / 2.0)).toFloat()
            return CameraModel(width, height, f, f, width / 2f, height / 2f, HEAD_TO_CAMERA)
        }

        /** provisional: 何も分からないときの水平画角。AURA の視野角（約70度）に合わせた仮の値 */
        const val DEFAULT_HFOV_DEG = 70.0

        /**
         * provisional: 頭からカメラへのずれ。AURA は LENS_POSE_* を返さないので、まずは
         * 「カメラは頭の位置にあり、同じ向き」とみなす。実機のマーカーのずれを見て調整する。
         */
        val HEAD_TO_CAMERA: Pose = Pose(Vector3.Zero, Quaternion.Identity)
    }
}
