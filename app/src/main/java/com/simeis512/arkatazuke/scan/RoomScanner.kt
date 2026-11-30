package com.simeis512.arkatazuke.scan

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Log
import androidx.xr.arcore.Anchor
import androidx.xr.arcore.AnchorCreateSuccess
import androidx.xr.arcore.ArDevice
import androidx.xr.arcore.Depth
import androidx.xr.arcore.PlaneLabel
import androidx.xr.arcore.RenderViewpoint
import androidx.xr.arcore.Plane
import androidx.xr.arcore.PlaneType
import androidx.xr.arcore.hitTest
import androidx.xr.runtime.AnchorPersistenceMode
import androidx.xr.runtime.DepthEstimationMode
import androidx.xr.runtime.DeviceTrackingMode
import androidx.xr.runtime.PlaneTrackingMode
import androidx.xr.runtime.Session
import androidx.xr.runtime.SessionConfigureSuccess
import androidx.xr.arcore.TrackingState
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Ray
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.scene
import com.simeis512.arkatazuke.device.CameraStream
import com.simeis512.arkatazuke.gemini.GeminiClient
import com.simeis512.arkatazuke.ui.ImageUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * 部屋スキャンの本体。
 *
 * 1. ARCore で頭の位置と平面（床・机・壁）を追い続ける
 * 2. 頭が止まって新しい方向を向いたら、外向きカメラで1枚撮り、そのときの頭の姿勢と一緒に残す
 * 3. 撮った画像を Gemini に送り、片付けが必要な物を枠つきで受け取る
 * 4. 枠の位置から光線を飛ばして平面に当て、部屋の中の3D位置にする
 * 5. 近くの同じ物はまとめ、アンカーとラベルを置く。終了時にアンカーを永続化して JSON に保存する
 */
class RoomScanner(
    private val context: Context,
    private val session: Session,
    private val gemini: () -> GeminiClient,
) {
    data class State(
        val running: Boolean = false,
        val keyframes: Int = 0,
        val analyzing: Int = 0,
        val trackingOk: Boolean = false,
        val planes: Int = 0,
        val map: RoomMap = RoomMap(),
        val log: List<String> = emptyList(),
        val saved: Boolean = false,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val store = RoomMapStore(context)
    private val markers = ItemMarkers(session) { log(it) }
    private val mapLock = Mutex()
    private var policy = KeyframePolicy()
    private var camera: CameraStream? = null
    private var loop: Job? = null
    private var queue = Channel<Shot>(Channel.UNLIMITED)
    private var nextKeyframeId = 0
    private var captureRequested = false
    private var watchingCapabilities = false
    private var depthEnabled = false

    private class Shot(val keyframe: Keyframe, val head: Pose, val jpeg: ByteArray, val camera: CameraModel, val depth: DepthSnapshot?)

    private fun log(s: String) {
        Log.i(TAG, s)
        // あとで adb から読めるよう、スキャンのログをファイルにも残す
        runCatching { store.logFile.appendText("${java.time.LocalTime.now().withNano(0)} $s\n") }
        _state.update { it.copy(log = (it.log + s).takeLast(MAX_LOG_LINES)) }
    }

    /** 新しいスキャンを始める（前回の結果は消す） */
    fun start() {
        if (loop != null) return
        if (!configure()) return
        clearPrevious()
        enterFullSpace()
        policy = KeyframePolicy()
        nextKeyframeId = 0
        queue = Channel(Channel.UNLIMITED)
        _state.value = State(running = true)
        val device = ArDevice.getInstance(session)
        val planes = Plane.subscribe(session)
        loop = scope.launch {
            val cam = runCatching { CameraStream.open(context) }
                .onFailure { log("カメラを開けません: ${it.message}") }
                .getOrNull() ?: return@launch stopLoop()
            camera = cam
            log("カメラ ${cam.cameraId}（水平画角 ${"%.0f".format(cam.model.horizontalFovDeg)}°）でスキャン開始。ゆっくり部屋を見回してください")
            launch { analyzeLoop() }
            while (isActive) {
                val d = device.state.value
                val tracking = d.trackingState == TrackingState.TRACKING
                _state.update { it.copy(trackingOk = tracking, planes = planes.value.size) }
                if (tracking) {
                    val forward = d.devicePose.rotation * Vector3.Forward
                    val auto = policy.update(System.currentTimeMillis(), forward)
                    if ((auto || captureRequested) && policy.count < policy.maxKeyframes) {
                        captureRequested = false
                        capture(cam, d.devicePose)
                        policy.markTaken(forward)
                    }
                }
                delay(POLL_MS)
            }
        }
    }

    /** 今向いている方向を撮る（自動撮影を待たずに） */
    fun captureNow() {
        captureRequested = true
    }

    /** 撮影をやめ、解析待ちが終わったらアンカーを永続化して保存する */
    fun stop() {
        val running = loop ?: return
        scope.launch {
            running.cancel()
            stopLoop()
            queue.close()
            log("撮影を終了。解析の残り ${_state.value.analyzing} 枚を待っています")
            while (_state.value.analyzing > 0) delay(200)
            save()
        }
    }

    private fun stopLoop() {
        camera?.close()
        camera = null
        loop = null
        _state.update { it.copy(running = false) }
    }

    /** 前回保存したマップを読み込み、保存済みアンカーにラベルを付け直す */
    fun loadPrevious() {
        if (!configure()) return
        val map = store.load() ?: return log("保存されたマップがありません")
        enterFullSpace()
        markers.clear()
        var restored = 0
        map.items.forEach { item ->
            val uuid = item.anchorUuid?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return@forEach
            val anchor = (runCatching { Anchor.load(session, uuid) }.getOrNull() as? AnchorCreateSuccess)?.anchor
            if (anchor != null) {
                markers.attach(item, anchor)
                restored++
            }
        }
        _state.value = State(map = map, keyframes = map.keyframes.size, saved = true)
        log("前回のマップ: ${map.items.size} 件のうち $restored 件をアンカーから復元しました")
    }

    fun close() {
        loop?.cancel()
        stopLoop()
        markers.clear()
        scope.cancel()
    }

    /**
     * AR のラベル（アプリのパネルの外に置く 3D コンテンツ）はホーム空間では表示されないので、フル空間に切り替える。
     * 2026-11-30 の実機スキャンで、ホーム空間のままではラベルが出なかった。
     */
    private fun enterFullSpace() {
        val scene = session.scene
        if (!watchingCapabilities) {
            watchingCapabilities = true
            scene.addSpatialCapabilitiesChangedListener { log("空間の機能が変わりました: ${it.joinToString()}") }
        }
        log("空間の機能: ${scene.spatialCapabilities.joinToString()}。フル空間に切り替えます")
        runCatching { scene.requestFullSpaceMode() }.onFailure { log("フル空間に切り替えられません: $it") }
    }

    /** ホーム空間に戻す（ラベルは見えなくなる） */
    fun exitFullSpace() {
        runCatching { session.scene.requestHomeSpaceMode() }
    }

    private fun configure(): Boolean {
        fun tryConfigure(depth: DepthEstimationMode) = runCatching {
            session.configure(
                session.config.copy(
                    deviceTracking = DeviceTrackingMode.SPATIAL,
                    planeTracking = PlaneTrackingMode.HORIZONTAL_AND_VERTICAL,
                    anchorPersistence = AnchorPersistenceMode.LOCAL,
                    depthEstimation = depth,
                )
            )
        }
        // 深度は服の山や袋の奥行きに使う。使えなければ平面だけで続ける
        var result = tryConfigure(DepthEstimationMode.SMOOTH_ONLY)
        depthEnabled = result.getOrNull() is SessionConfigureSuccess
        if (!depthEnabled) {
            log("深度推定を使えません（${result.exceptionOrNull()?.message ?: result.getOrNull()?.javaClass?.simpleName}）。平面だけで位置を決めます")
            result = tryConfigure(DepthEstimationMode.DISABLED)
        }
        val ok = result.getOrNull() is SessionConfigureSuccess
        if (!ok) log("ARCore の設定に失敗: ${result.exceptionOrNull()?.message ?: result.getOrNull()?.javaClass?.simpleName}")
        return ok
    }

    /** 今の左目の深度マップと視点を写し取る（バッファは ARCore が使い回すのでコピーする） */
    private fun snapshotDepth(): DepthSnapshot? {
        if (!depthEnabled) return null
        return runCatching {
            val st = Depth.left(session).state.value
            val buf = st.smoothDepthMap ?: st.rawDepthMap ?: return null
            val view = RenderViewpoint.left(session).state.value
            val data = FloatArray(st.width * st.height)
            buf.duplicate().apply { rewind() }.get(data)
            val f = view.fieldOfView
            DepthSnapshot(st.width, st.height, data, view.pose, f.angleLeft, f.angleRight, f.angleUp, f.angleDown)
        }.onFailure { log("深度を取れません: $it") }.getOrNull()
    }

    /** 前回のラベル・アンカー・保存ファイルを消す */
    private fun clearPrevious() {
        markers.clear()
        store.load()?.items?.mapNotNull { it.anchorUuid }?.forEach { uuid ->
            runCatching { Anchor.unpersist(session, UUID.fromString(uuid)) }
        }
        store.clear()
    }

    private suspend fun capture(cam: CameraStream, head: Pose) {
        val depth = snapshotDepth()
        val frame = runCatching { cam.nextFrame(timeoutMs = 3_000) }
            .onFailure { log("撮影に失敗: ${it.message}") }
            .getOrNull() ?: return
        val id = nextKeyframeId++
        // Gemini に送るのは縮小版。座標は 0〜1000 の正規化なので、縮小してもカメラモデルはそのまま使える
        val jpeg = withContext(Dispatchers.Default) {
            val bmp = BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size)
                ?: return@withContext null
            ImageUtil.toJpeg(ImageUtil.scaleDown(bmp))
        } ?: return log("画像をデコードできませんでした")
        val file = store.keyframeFile(id)
        withContext(Dispatchers.IO) {
            file.writeBytes(jpeg)
            depth?.let { store.saveDepth(id, it) }
        }
        val r = head.rotation
        val kf = Keyframe(id, file.name, System.currentTimeMillis(), head.translation, listOf(r.x, r.y, r.z, r.w))
        mapLock.withLock {
            _state.update { it.copy(keyframes = it.keyframes + 1, analyzing = it.analyzing + 1, map = it.map.copy(keyframes = it.map.keyframes + kf)) }
        }
        log("${id + 1} 枚目を撮影（${frame.exposure}${if (depth != null) "、深度あり" else ""}）")
        queue.send(Shot(kf, head, jpeg, cam.model, depth))
    }

    private suspend fun analyzeLoop() {
        for (shot in queue) {
            try {
                analyze(shot)
            } catch (e: Exception) {
                log("${shot.keyframe.id + 1} 枚目の解析に失敗: ${e.message}")
            } finally {
                _state.update { it.copy(analyzing = it.analyzing - 1) }
            }
        }
    }

    private suspend fun analyze(shot: Shot) {
        val detected = gemini().detectItems(shot.jpeg)
        val placer = ItemPlacer(
            camera = shot.camera,
            hitTest = ::surfaceHits,
            depthHit = { ray -> shot.depth?.raycast(ray) },
            floorY = floorHeight(),
        )
        var added = 0
        mapLock.withLock {
            var map = _state.value.map
            for (d in detected) {
                val placed = placer.place(shot.head, d.box2d)
                log("  ${d.name}: ${placed.placement} ${placed.surface} 平面=${placed.planeDistance?.let { "%.2f".format(it) }} 深度=${placed.depthDistance?.let { "%.2f".format(it) }}")
                val found = MappedItem(
                    id = UUID.randomUUID().toString(),
                    name = d.name,
                    category = d.category,
                    suggestedAction = d.suggestedAction,
                    priority = d.priority,
                    position = placed.position,
                    placement = placed.placement,
                    surface = placed.surface,
                    keyframeId = shot.keyframe.id,
                    box2d = d.box2d,
                )
                val (items, changed) = RoomMapMerger.add(map.items, found)
                if (changed.seenCount == 1) added++
                map = map.copy(items = items)
                markers.show(changed, shot.head.translation)
            }
            map = map.copy(keyframes = map.keyframes.map { if (it.id == shot.keyframe.id) it.copy(itemCount = detected.size) else it })
            _state.update { it.copy(map = map) }
        }
        log("${shot.keyframe.id + 1} 枚目: ${detected.size} 件を検出（新規 $added 件）")
    }

    /** 床の高さ。見つかっている床の平面のうち一番低いもの */
    private fun floorHeight(): Float? = Plane.subscribe(session).value
        .map { it.state.value }
        .filter { it.label == PlaneLabel.FLOOR && it.trackingState == TrackingState.TRACKING }
        .minOfOrNull { it.centerPose.translation.y }

    private fun surfaceHits(ray: Ray): List<SurfaceHit> =
        runCatching { hitTest(session, ray) }.getOrDefault(emptyList()).mapNotNull { hit ->
            val plane = hit.trackable as? Plane ?: return@mapNotNull null
            SurfaceHit(
                distance = hit.distance,
                position = hit.hitPose.translation,
                label = plane.state.value.label.toString(),
                upwardFacing = plane.type == PlaneType.HORIZONTAL_UPWARD_FACING,
            )
        }

    private suspend fun save() {
        mapLock.withLock {
            var map = _state.value.map
            val items = map.items.map { item ->
                val anchor = markers.anchorOf(item.id) ?: return@map item
                val uuid = withTimeoutOrNull(PERSIST_TIMEOUT_MS) {
                    runCatching { anchor.persist() }.onFailure { log("「${item.name}」のアンカーを保存できません: $it") }.getOrNull()
                } ?: null.also { log("「${item.name}」のアンカー保存がタイムアウトまたは失敗") }
                item.copy(anchorUuid = uuid?.toString())
            }
            val planes = Plane.subscribe(session).value
                .filter { it.state.value.subsumedBy == null && it.state.value.trackingState == TrackingState.TRACKING }
                .map {
                    val s = it.state.value
                    PlaneSummary(s.label.toString(), s.centerPose.translation, s.extents.width, s.extents.height)
                }
            map = map.copy(items = items, planes = planes)
            withContext(Dispatchers.IO) { store.save(map) }
            _state.update { it.copy(map = map, saved = true) }
            log("保存しました: 物 ${items.size} 件（アンカー保存 ${items.count { it.anchorUuid != null }} 件）、平面 ${planes.size} 枚")
        }
    }

    companion object {
        private const val TAG = "RoomScanner"
        private const val POLL_MS = 100L
        private const val MAX_LOG_LINES = 30
        private const val PERSIST_TIMEOUT_MS = 5_000L
    }
}
