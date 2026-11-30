package com.simeis512.arkatazuke.scan

import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Ray
import androidx.xr.runtime.math.Vector3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanLogicTest {
    private val camera = CameraModel.fromPhysical(1920, 1080, focalLengthMm = 2.4f, sensorWidthMm = 3.2f)

    private fun assertVec(expected: Vector3, actual: Vector3, eps: Float = 1e-3f) {
        assertEquals(expected.x, actual.x, eps)
        assertEquals(expected.y, actual.y, eps)
        assertEquals(expected.z, actual.z, eps)
    }

    /** y = height の水平な床だけがある部屋のヒットテスト */
    private fun floorAt(height: Float): (Ray) -> List<SurfaceHit> = { ray ->
        if (ray.direction.y >= 0f) emptyList() else {
            val t = (height - ray.origin.y) / ray.direction.y
            listOf(SurfaceHit(t, ray.origin + ray.direction * t, "FLOOR", upwardFacing = true))
        }
    }

    @Test
    fun cameraModel_estimatesFovFromSensor() {
        // 2.4mm / 3.2mm * 1920 = 1440px → 水平画角 約67度
        assertEquals(1440f, camera.fx, 1e-3f)
        assertEquals(67.38f, camera.horizontalFovDeg, 0.05f)
    }

    @Test
    fun imageCenter_pointsForward() {
        assertVec(Vector3(0f, 0f, -1f), camera.directionInCamera(960f, 540f))
    }

    @Test
    fun imageCorners_followArcoreAxes() {
        val topLeft = camera.directionInCamera(0f, 0f)
        assertTrue("左は -x", topLeft.x < 0f)
        assertTrue("上は +y", topLeft.y > 0f)
    }

    @Test
    fun rayInWorld_usesHeadRotation() {
        // 右（-y 軸まわり）に 90 度向いた頭なら、画像の中心は +x 方向
        val head = Pose(Vector3(1f, 1.5f, 0f), Quaternion.fromAxisAngle(Vector3.Up, -90f))
        val ray = camera.rayInWorldNormalized(head, 500f, 500f)
        assertVec(Vector3(1f, 1.5f, 0f), ray.origin)
        assertVec(Vector3(1f, 0f, 0f), ray.direction)
    }

    @Test
    fun placer_hitsFloorBelowBox() {
        // 目の高さ 1.5m、床 y=0、45度下を見ている。画像の中心の枠は床の約1.5m先
        val head = Pose(Vector3(0f, 1.5f, 0f), Quaternion.fromAxisAngle(Vector3.Right, -45f))
        val placer = ItemPlacer(camera, floorAt(0f))
        val placed = placer.place(head, listOf(450, 450, 550, 550))
        assertEquals(Placement.PLANE_HIT, placed.placement)
        assertEquals("FLOOR", placed.surface)
        assertEquals(0f, placed.position.y, 1e-3f)
        assertEquals(0f, placed.position.x, 1e-3f)
        // 枠の下寄りの点を使うので、真ん中（1.5m）より少し手前
        assertTrue(placed.position.z > -1.5f && placed.position.z < -1.2f)
    }

    @Test
    fun placer_fallsBackWhenNothingIsHit() {
        val head = Pose(Vector3(0f, 1.5f, 0f))
        val placed = ItemPlacer(camera, { emptyList() }).place(head, listOf(400, 400, 600, 600))
        assertEquals(Placement.ESTIMATED, placed.placement)
        assertVec(Vector3(0f, 1.5f, -ItemPlacer.FALLBACK_DISTANCE_M), placed.position)
    }

    private fun item(
        name: String,
        pos: Vector3,
        placement: Placement = Placement.PLANE_HIT,
        category: String = "衣類",
        keyframe: Int = 0,
    ) = MappedItem(
        id = name + pos, name = name, category = category, suggestedAction = "", priority = 2,
        position = pos, placement = placement, surface = "FLOOR", keyframeId = keyframe, box2d = listOf(0, 0, 10, 10),
    )

    @Test
    fun merger_combinesNearbySameItem() {
        val first = item("Tシャツ", Vector3(0f, 0f, -1f))
        val (items, merged) = RoomMapMerger.add(listOf(first), item("T シャツ", Vector3(0.2f, 0f, -1f), keyframe = 1))
        assertEquals(1, items.size)
        assertEquals(first.id, merged.id)
        assertEquals(2, merged.seenCount)
        assertEquals(0.1f, merged.position.x, 1e-4f)
        assertEquals(listOf(0, 1), merged.seenKeyframes)
    }

    @Test
    fun merger_neverMergesItemsFromTheSameImage() {
        // 同じ写真に写った別々の書類は、近くても1つにしない
        val (items, _) = RoomMapMerger.add(
            listOf(item("書類", Vector3(0f, 0f, -1f), category = "書類")),
            item("書類", Vector3(0.1f, 0f, -1f), category = "書類"),
        )
        assertEquals(2, items.size)
    }

    @Test
    fun merger_needsCloserDistanceWhenOnlyCategoryMatches() {
        val base = listOf(item("雑誌", Vector3(0f, 0f, -1f), category = "書類"))
        assertEquals(2, RoomMapMerger.add(base, item("封筒", Vector3(0.3f, 0f, -1f), category = "書類", keyframe = 1)).first.size)
        assertEquals(1, RoomMapMerger.add(base, item("封筒", Vector3(0.1f, 0f, -1f), category = "書類", keyframe = 1)).first.size)
    }

    @Test
    fun merger_keepsFarItemsApart() {
        val (items, _) = RoomMapMerger.add(listOf(item("Tシャツ", Vector3(0f, 0f, -1f))), item("Tシャツ", Vector3(2f, 0f, -1f), keyframe = 1))
        assertEquals(2, items.size)
    }

    @Test
    fun merger_prefersPlaneHitOverEstimate() {
        val estimated = item("本", Vector3(0f, 0.5f, -1f), Placement.ESTIMATED, "本")
        val (items, merged) = RoomMapMerger.add(listOf(estimated), item("本", Vector3(0.1f, 0.3f, -1f), category = "本", keyframe = 1))
        assertEquals(1, items.size)
        assertEquals(estimated.id, merged.id)
        assertEquals(Placement.PLANE_HIT, merged.placement)
        assertVec(Vector3(0.1f, 0.3f, -1f), merged.position)
    }

    @Test
    fun keyframePolicy_capturesWhenStillAndNewDirection() {
        val policy = KeyframePolicy(minAngleDeg = 30f, maxStillSpeedDegPerSec = 12f, stillDurationMs = 600)
        val forward = Vector3(0f, 0f, -1f)
        var t = 0L
        assertFalse(policy.update(t, forward))
        var shot = false
        while (t < 1000 && !shot) {
            t += 100
            shot = policy.update(t, forward)
        }
        assertTrue("止まっていれば撮る", shot)
        assertTrue(t >= 600)
        policy.markTaken(forward)
        // 同じ方向ではもう撮らない
        repeat(10) { t += 100; assertFalse(policy.update(t, forward)) }
    }

    @Test
    fun keyframePolicy_waitsWhileHeadMoves() {
        val policy = KeyframePolicy(minAngleDeg = 30f, maxStillSpeedDegPerSec = 12f, stillDurationMs = 600)
        var t = 0L
        var yaw = 0f
        repeat(20) {
            // 100ms ごとに 5 度 = 50 度/秒で回り続ける
            val f = Quaternion.fromAxisAngle(Vector3.Up, yaw) * Vector3.Forward
            assertFalse(policy.update(t, f))
            t += 100
            yaw += 5f
        }
    }

    private fun wall(distance: Float) = DepthSnapshot(
        width = 32, height = 32, depth = FloatArray(32 * 32) { distance }, viewPose = Pose(),
        angleLeft = Math.toRadians(-30.0).toFloat(), angleRight = Math.toRadians(30.0).toFloat(),
        angleUp = Math.toRadians(20.0).toFloat(), angleDown = Math.toRadians(-20.0).toFloat(),
    )

    @Test
    fun depthRaycast_hitsWallInFront() {
        val w = wall(2f)
        assertEquals(2f, w.raycast(Ray(Vector3.Zero, Vector3.Forward))!!, 0.03f)
        // 10度右へ: 像面からの距離が 2m になるのは 2/cos10° ≒ 2.03m 先
        val dir = Quaternion.fromAxisAngle(Vector3.Up, -10f) * Vector3.Forward
        assertEquals(2.03f, w.raycast(Ray(Vector3.Zero, dir))!!, 0.03f)
        // 視野の外は当たらない
        assertEquals(null, w.raycast(Ray(Vector3.Zero, Vector3.Backward)))
    }

    @Test
    fun placer_prefersDepthWhenObjectIsAboveFloor() {
        // 床の手前 1m に盛り上がった物がある: 深度は平面より近い
        val head = Pose(Vector3(0f, 1.5f, 0f), Quaternion.fromAxisAngle(Vector3.Right, -45f))
        val placer = ItemPlacer(camera, floorAt(0f), depthHit = { 1.0f })
        val placed = placer.place(head, listOf(450, 450, 550, 550))
        assertEquals(Placement.DEPTH_HIT, placed.placement)
        assertEquals(1.0f, Vector3.distance(head.translation, placed.position), 1e-3f)
    }

    @Test
    fun placer_usesPlaneWhenOutsideDepth() {
        // 深度の範囲外（カメラの画角は深度より広い）なら平面を使う
        val head = Pose(Vector3(0f, 1.5f, 0f), Quaternion.fromAxisAngle(Vector3.Right, -45f))
        val placer = ItemPlacer(camera, floorAt(0f), depthHit = { null })
        assertEquals(Placement.PLANE_HIT, placer.place(head, listOf(450, 450, 550, 550)).placement)
    }

    @Test
    fun placer_usesFloorHeightWhenNoPlaneIsHit() {
        val head = Pose(Vector3(0f, 1.5f, 0f), Quaternion.fromAxisAngle(Vector3.Right, -45f))
        val placed = ItemPlacer(camera, { emptyList() }, floorY = 0f).place(head, listOf(450, 450, 550, 550))
        assertEquals(Placement.ESTIMATED, placed.placement)
        assertEquals("FLOOR", placed.surface)
        assertEquals(0f, placed.position.y, 1e-3f)
    }

    @Test
    fun depthRaycast_skipsLowConfidencePixels() {
        val base = wall(2f)
        val unsure = DepthSnapshot(
            base.width, base.height, base.depth, base.viewPose,
            base.angleLeft, base.angleRight, base.angleUp, base.angleDown,
            confidence = ByteArray(32 * 32) { 10 },
        )
        assertEquals(null, unsure.raycast(Ray(Vector3.Zero, Vector3.Forward)))
    }

    @Test
    fun confidentFraction_looksAtTheCenter() {
        // 中央 60% だけ確か（255）、周りは 0 → 中央部の割合は 1
        val w = 100
        val h = 100
        val conf = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            if (x in 20 until 80 && y in 20 until 80) 255 else 0
        }
        assertEquals(1f, DepthConfidence.confidentFraction(w, h) { conf[it] }, 1e-6f)
        assertEquals(0f, DepthConfidence.confidentFraction(w, h) { 0 }, 1e-6f)
    }

    @Test
    fun depthAdjust_movesOnlyAlongTheViewLine() {
        val viewer = Vector3(0f, 1.5f, 0f)
        val item = Vector3(0f, 0f, -1.5f)
        val farther = DepthAdjust.move(item, viewer, 0.1f)
        assertEquals(Vector3.distance(viewer, item) + 0.1f, Vector3.distance(viewer, farther), 1e-4f)
        // 向きは変わらない
        assertEquals(0f, Vector3.angleBetween(item - viewer, farther - viewer), 0.01f)
        // 頭より手前（後ろ）には行かない
        val tooNear = DepthAdjust.move(item, viewer, -10f)
        assertEquals(DepthAdjust.MIN_DISTANCE_M, Vector3.distance(viewer, tooNear), 1e-4f)
    }

    @Test
    fun ghost_searchesAlongTheLabelAxis() {
        val w = wall(2f)
        val axis = Vector3(0f, 0f, -1f)
        // ラベルが 1.2m 先（手前すぎる）→ 2m 先の壁にゴースト
        val ghost = LabelAdjuster.findSurface(Vector3(0f, 0f, -1.2f), axis, w)
        assertEquals(-2f, ghost!!.z, 0.03f)
        // ラベルがほぼ壁の位置 → ゴーストなし
        assertEquals(null, LabelAdjuster.findSurface(Vector3(0f, 0f, -1.95f), axis, w))
        // ラベルが壁の奥（3m）にあっても、手前の壁に戻せる
        assertEquals(-2f, LabelAdjuster.findSurface(Vector3(0f, 0f, -3f), axis, w)!!.z, 0.03f)
        // 深度がなければゴーストなし
        assertEquals(null, LabelAdjuster.findSurface(Vector3(0f, 0f, -1.2f), axis, null))
    }

    /** 何回か更新して落ち着いた値（1回の更新で動く量に上限があるため） */
    private fun settle(tracker: DragTracker, ray: Ray): Float {
        repeat(100) { tracker.update(ray) }
        return tracker.offset
    }

    @Test
    fun drag_followsThePointerAlongTheAxis() {
        val start = Vector3(0f, 0f, -2f)
        val axis = Vector3(0f, 0f, -1f)
        // 横（x=1）からラベルをつかみ、軸上の z=-2.5 を指す → 0.5m 奥
        val grab = Ray(Vector3(1f, 0f, 0f), Vector3(-1f, 0f, -2f))
        val tracker = DragTracker(start, axis, grab)
        assertTrue(tracker.follow)
        assertEquals("つかんだだけでは動かない", 0f, tracker.update(grab), 1e-4f)
        assertEquals(0.5f, settle(tracker, Ray(Vector3(1f, 0f, 0f), Vector3(-1f, 0f, -2.5f))), 1e-3f)
    }

    @Test
    fun drag_doesNotJumpWhenThePointerTurnsParallel() {
        val start = Vector3(0f, 0f, -2f)
        val axis = Vector3(0f, 0f, -1f)
        val tracker = DragTracker(start, axis, Ray(Vector3(1f, 0f, 0f), Vector3(-1f, 0f, -2f)))
        settle(tracker, Ray(Vector3(1f, 0f, 0f), Vector3(-1f, 0f, -2.3f)))
        val before = tracker.offset
        // 軸とほぼ平行な光線（交点が遠くへ飛ぶ向き）では止まる
        assertEquals(before, tracker.update(Ray(Vector3(1f, 0f, 0f), Vector3(-0.1f, 0f, -1f))), 1e-4f)
        // 1回の更新ではわずかしか動かない
        val far = Ray(Vector3(1f, 0f, 0f), Vector3(-1f, 0f, -0.2f))
        assertEquals(DragTracker.MAX_STEP_M, kotlin.math.abs(tracker.update(far) - before), 1e-4f)
        // 動ける範囲で止まる
        assertTrue(settle(tracker, Ray(Vector3(1f, 0f, 0f), Vector3(-1f, 0f, -20f))) <= DragTracker.MAX_AWAY_M + 1e-4f)
    }

    @Test
    fun drag_pushesWhenGrabbedAlongTheAxis() {
        val start = Vector3(0f, 0f, -2f)
        val axis = Vector3(0f, 0f, -1f)
        val tracker = DragTracker(start, axis, Ray(Vector3(0f, 0f, 0f), axis))
        assertFalse(tracker.follow)
        // 手を 0.1m 前へ出した分の PUSH_GAIN 倍
        assertEquals(0.1f * DragTracker.PUSH_GAIN, settle(tracker, Ray(Vector3(0f, 0f, -0.1f), axis)), 1e-4f)
    }

    @Test
    fun labelAxis_isPerpendicularToTheLabelAndAwayFromTheViewer() {
        val pose = ItemMarkers.facingPose(Vector3(0f, 0f, -2f), viewer = Vector3(0f, 1f, 0f))
        val axis = LabelAdjuster.axisOf(pose)
        val expected = (Vector3(0f, 0f, -2f) - Vector3(0f, 1f, 0f)).toNormalized()
        assertEquals(0f, Vector3.angleBetween(axis, expected), 0.1f)
    }

    @Test
    fun rayLine_runsAlongTheLineAndFacesTheHead() {
        val from = Vector3(0f, 0f, 0f)
        val to = Vector3(0f, 0f, -2f)
        val pose = RayLine.linePose(from, to, head = Vector3(0f, 1f, -1f))!!
        assertEquals(-1f, pose.translation.z, 1e-4f)
        // パネルの縦 (+Y) が線の向き、表 (+Z) が頭の方
        assertEquals(0f, Vector3.angleBetween(pose.rotation * Vector3.Up, Vector3(0f, 0f, -1f)), 0.1f)
        assertEquals(0f, Vector3.angleBetween(pose.rotation * Vector3.Backward, Vector3.Up), 0.1f)
    }

    @Test
    fun keyframePolicy_reportsStillness() {
        val policy = KeyframePolicy(maxStillSpeedDegPerSec = 12f)
        policy.update(0, Vector3.Forward)
        policy.update(100, Quaternion.fromAxisAngle(Vector3.Up, 10f) * Vector3.Forward)
        assertFalse(policy.isStill)
        policy.update(200, Quaternion.fromAxisAngle(Vector3.Up, 10f) * Vector3.Forward)
        assertTrue(policy.isStill)
    }

    @Test
    fun frameAlign_recoversYawAndShift() {
        val turn = Quaternion.fromAxisAngle(Vector3.Up, 30f)
        val shift = Vector3(1f, -0.2f, 2f)
        val old = listOf(Vector3(0f, 0f, -1f), Vector3(1f, 0.5f, -2f), Vector3(-1f, 0f, -1.5f))
        val new = old.map { turn * it + shift }
        val t = FrameAlign.fit(old, new)!!
        old.zip(new).forEach { (o, n) -> assertVec(n, FrameAlign.apply(t, o)) }
        // 1組だけなら平行移動だけ
        val one = FrameAlign.fit(listOf(old[0]), listOf(new[0]))!!
        assertVec(new[0], FrameAlign.apply(one, old[0]))
        assertEquals(null, FrameAlign.fit(emptyList(), emptyList()))
    }
}
