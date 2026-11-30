package com.simeis512.arkatazuke.scan

import android.content.Context
import android.graphics.Bitmap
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
import androidx.xr.runtime.Config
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
    enum class Phase {
        IDLE,

        /** 部屋を見回して平面と深度を集める（まだ撮らない） */
        MAPPING,

        /** 撮影して Gemini に解析させる */
        CAPTURING,
    }

    data class State(
        val phase: Phase = Phase.IDLE,
        val floorFound: Boolean = false,
        val depthPreview: Bitmap? = null,
        /** 見ている方向の深度のうち、確かな画素の割合（0〜1、分からなければ null） */
        val confidence: Float? = null,
        /** 撮影までの残り秒数（カウントダウン中だけ） */
        val countdown: Int? = null,
        val keyframes: Int = 0,
        val analyzing: Int = 0,
        val trackingOk: Boolean = false,
        val planes: Int = 0,
        val map: RoomMap = RoomMap(),
        val log: List<String> = emptyList(),
        val saved: Boolean = false,
        /** 撮影した画像を空間に出しているか */
        val photosVisible: Boolean = true,
    ) {
        val running: Boolean get() = phase != Phase.IDLE
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val store = RoomMapStore(context)
    /** AR のラベル。ステップ3のガイド（CleanupGuide）も同じラベルを使う */
    internal val markers = ItemMarkers(session) { log(it) }
    private val countdownDisplay = FloatingText.countdown(session)

    /** 撮影した画像を、撮った場所に浮かべる。解析の状況もここに出す */
    private val photos = KeyframePhotos(session).also { markers.hoverObserver = ::onLabelHover }
    private val adjuster = LabelAdjuster(session, markers, ::snapshotDepth) { id, position -> moveItem(id, position) }

    /** カウントダウンを始めた時刻と、そのときの頭の向き（カウントダウン中でなければ null） */
    private var countdownStart: Pair<Long, Vector3>? = null
    private val mapLock = Mutex()
    private var policy = KeyframePolicy()
    private var loop: Job? = null
    private var queue = Channel<Shot>(Channel.UNLIMITED)
    private var nextKeyframeId = 0
    private var captureRequested = false
    private var watchingCapabilities = false
    private var depthEnabled = false
    private var loggedConfidence = false

    private class Shot(val keyframe: Keyframe, val head: Pose, val jpeg: ByteArray, val camera: CameraModel, val depth: DepthSnapshot?)

    private fun log(s: String) {
        Log.i(TAG, s)
        // あとで adb から読めるよう、スキャンのログをファイルにも残す
        runCatching { store.logFile.appendText("${java.time.LocalTime.now().withNano(0)} $s\n") }
        _state.update { it.copy(log = (it.log + s).takeLast(MAX_LOG_LINES)) }
    }

    /**
     * 新しいスキャンを始める（前回の結果は消す）。まずは見回して平面と深度を集める段階（MAPPING）から。
     * 2026-11-30 の実機スキャンで、開始直後に撮った1枚は深度も平面もまだ揃っておらず奥行きがずれたため、
     * 撮影は startCapturing() で別に始める。
     */
    fun start() {
        if (loop != null) return
        if (!configure()) return
        clearPrevious()
        enterFullSpace()
        policy = KeyframePolicy()
        nextKeyframeId = 0
        queue = Channel(Channel.UNLIMITED)
        _state.value = State(phase = Phase.MAPPING)
        log("部屋をゆっくり見回してください。パネルの深度の画像が落ち着いたら「撮影を始める」を押してください")
        val device = ArDevice.getInstance(session)
        val planes = Plane.subscribe(session)
        loop = scope.launch {
            launch { analyzeLoop() }
            var lastPreview = 0L
            while (isActive) {
                val now = System.currentTimeMillis()
                val d = device.state.value
                val tracking = d.trackingState == TrackingState.TRACKING
                _state.update { it.copy(trackingOk = tracking, planes = planes.value.size, floorFound = floorHeight() != null) }
                if (_state.value.phase == Phase.MAPPING && now - lastPreview >= PREVIEW_INTERVAL_MS) {
                    lastPreview = now
                    depthPreview()?.let { bmp -> _state.update { it.copy(depthPreview = bmp) } }
                }
                if (tracking && _state.value.phase == Phase.CAPTURING) {
                    stepCapturing(now, device, d.devicePose)
                }
                delay(POLL_MS)
            }
        }
    }

    /**
     * 撮影段階の1ステップ。頭が止まって新しい方向を向き、深度が十分に確かならカウントダウンを始め、
     * 目の前に残り秒数を出す。途中で頭が動いたらやめる。0 になったら撮る。
     */
    private suspend fun stepCapturing(now: Long, device: ArDevice, head: Pose) {
        val forward = head.rotation * Vector3.Forward
        val ready = policy.update(now, forward)
        val confidence = currentConfidence()
        _state.update { it.copy(confidence = confidence) }
        if (captureRequested) {
            captureRequested = false
            cancelCountdown()
            capture(device)
            policy.markTaken(forward)
            return
        }
        val start = countdownStart
        if (start == null) {
            val confident = confidence == null || confidence >= DepthConfidence.READY_FRACTION
            if (ready && confident && policy.count < policy.maxKeyframes) {
                countdownStart = now to forward
                countdownDisplay.showInFront(head, secondsText(COUNTDOWN_MS))
                _state.update { it.copy(countdown = seconds(COUNTDOWN_MS)) }
            }
            return
        }
        val moved = !policy.isStill || Vector3.angleBetween(start.second, forward) > COUNTDOWN_MAX_DRIFT_DEG
        if (moved) {
            cancelCountdown()
            return
        }
        val remaining = COUNTDOWN_MS - (now - start.first)
        if (remaining > 0) {
            countdownDisplay.update(secondsText(remaining))
            _state.update { it.copy(countdown = seconds(remaining)) }
            return
        }
        countdownDisplay.update("撮影中…")
        capture(device)
        policy.markTaken(forward)
        cancelCountdown()
    }

    private fun cancelCountdown() {
        countdownStart = null
        countdownDisplay.hide()
        _state.update { it.copy(countdown = null) }
    }

    private fun seconds(ms: Long) = ((ms + 999) / 1000).toInt()
    private fun secondsText(ms: Long) = "${seconds(ms)}"

    /** 今の深度の中央部の信頼度（確かな画素の割合）。信頼度が取れなければ null */
    private fun currentConfidence(): Float? {
        if (!depthEnabled) return null
        return runCatching {
            val st = Depth.left(session).state.value
            val conf = st.smoothConfidenceMap ?: st.rawConfidenceMap ?: return null
            DepthConfidence.confidentFraction(st.width, st.height, conf.duplicate().apply { rewind() })
        }.getOrNull()
    }

    /** 見回しを終えて撮影を始める */
    fun startCapturing() {
        if (_state.value.phase != Phase.MAPPING) return
        _state.update { it.copy(phase = Phase.CAPTURING, depthPreview = null) }
        log("撮影を開始。散らかったところへ顔を向けて止めると、目の前にカウントダウンが出て撮影します")
    }

    /** 今の深度マップの画像（深度が使えなければ null） */
    private fun depthPreview(): Bitmap? {
        if (!depthEnabled) return null
        return runCatching {
            val st = Depth.left(session).state.value
            val buf = st.smoothDepthMap ?: st.rawDepthMap ?: return null
            val conf = (st.smoothConfidenceMap ?: st.rawConfidenceMap)?.duplicate()?.apply { rewind() }
            if (!loggedConfidence && conf != null) {
                loggedConfidence = true
                log("深度の信頼度: ${DepthConfidence.summary(st.width, st.height, conf)}")
            }
            DepthImage.toBitmap(st.width, st.height, buf.duplicate().apply { rewind() }, conf)
        }.getOrNull()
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
        cancelCountdown()
        loop = null
        _state.update { it.copy(phase = Phase.IDLE) }
    }

    /** 前回保存したマップを読み込み、保存済みアンカーにラベルを付け直す */
    fun loadPrevious() {
        if (!configure()) return
        val map = store.load() ?: return log("保存されたマップがありません")
        enterFullSpace()
        markers.clear()
        photos.clear()
        val restored = map.items.count { markers.restore(it) }
        _state.value = State(map = map, keyframes = map.keyframes.size, saved = true, photosVisible = _state.value.photosVisible)
        log("前回のマップ: ${map.items.size} 件のうち $restored 件をアンカーから復元しました")
        log("アンカー（読み込み直後）: ${markers.describeAnchors()}")
        scope.launch { syncPositionsToAnchors() }
    }

    /**
     * 保存した座標は前回の ARCore の空間のもので、開き直すと原点が変わる。
     * アンカーが今の空間で見つかったら、物の座標をラベルの今の位置に置き直す。
     * そうしないと、奥行きを直すときなどに古い座標と新しい座標が混ざり、ラベルが大きく飛ぶ
     * （2026-12-01 の実機で、前回のマップを開いてから動かすと 2.4m 飛んだ）。
     */
    private suspend fun syncPositionsToAnchors() {
        val ok = withTimeoutOrNull(ANCHOR_WAIT_MS) {
            while (!markers.anchorsTracking) delay(200)
            true
        } ?: false
        log("アンカー（${if (ok) "追跡できた" else "追跡待ちのまま"}）: ${markers.describeAnchors()}")
        mapLock.withLock {
            val map = _state.value.map
            var maxShift = 0f
            val olds = mutableListOf<Vector3>()
            val news = mutableListOf<Vector3>()
            val items = map.items.map { item ->
                val now = markers.worldPosition(item.id) ?: return@map item
                maxShift = maxOf(maxShift, Vector3.distance(now, item.position))
                olds += item.position
                news += now
                item.copy(position = now)
            }
            // 撮影したときの頭の姿勢と平面は、物の座標の組から求めた変換で今の空間に直す
            val t = FrameAlign.fit(olds, news)
            val keyframes = if (t == null) map.keyframes else map.keyframes.map { k ->
                val q = t.rotation * k.headPose.rotation
                k.copy(headPosition = FrameAlign.apply(t, k.headPosition), headRotation = listOf(q.x, q.y, q.z, q.w))
            }
            val planes = if (t == null) map.planes else map.planes.map { it.copy(center = FrameAlign.apply(t, it.center)) }
            _state.update { it.copy(map = map.copy(items = items, keyframes = keyframes, planes = planes)) }
            log("物の座標を今の空間に合わせました（保存した座標との差 最大 %.2f m）".format(maxShift))
            if (t != null) log("前回の空間からの変換: 移動 %.2f m".format(t.translation.length))
            keyframes.forEach { k ->
                val bmp = withContext(Dispatchers.IO) {
                    runCatching { BitmapFactory.decodeFile(store.keyframeFile(k.id).path) }.getOrNull()
                }
                photos.show(k.id, k.headPose, bmp, "\uD83D\uDCF7${k.id + 1}  物 ${k.itemCount} 件")
            }
        }
    }

    /** 物の扱い（しまう／捨てる／対象外）や置き場所の役割を変え、ラベルを描き直して保存する */
    fun setDecision(id: String, decision: Decision) {
        scope.launch {
            mapLock.withLock {
                val map = _state.value.map
                val item = map.items.firstOrNull { it.id == id } ?: return@withLock
                val changed = item.copy(decision = decision)
                markers.updateItem(changed)
                _state.update { s -> s.copy(map = map.copy(items = map.items.map { if (it.id == id) changed else it })) }
            }
            if (_state.value.phase == Phase.IDLE) save()
        }
    }

    /**
     * 今見ている所（視線の先の面）に置き場所を足す。ゴミ袋を置いた所や、仮置きの箱など、スキャンで見つからなかった行き先を決める。
     * 深度で面に当たればそこ、なければ平面、どちらもなければ 1.2m 先に置く。
     */
    fun addPlaceAtGaze(name: String, decision: Decision) {
        if (_state.value.map.items.isEmpty() && _state.value.phase == Phase.IDLE) loadPrevious()
        scope.launch {
            val d = ArDevice.getInstance(session).state.value
            if (d.trackingState != TrackingState.TRACKING) return@launch log("頭の位置が分からないので、置き場所を足せません")
            val head = d.devicePose
            val ray = Ray(head.translation, (head.rotation * Vector3.Forward).toNormalized())
            val depthT = snapshotDepth()?.raycast(ray)
            val plane = surfaceHits(ray).minByOrNull { it.distance }
            val (position, placement) = when {
                depthT != null -> ray.origin + ray.direction * depthT to Placement.DEPTH_HIT
                plane != null -> plane.position to Placement.PLANE_HIT
                else -> ray.origin + ray.direction * GAZE_FALLBACK_M to Placement.ESTIMATED
            }
            val item = MappedItem(
                id = UUID.randomUUID().toString(),
                name = name,
                category = com.simeis512.arkatazuke.gemini.DetectionSchema.STORAGE_CATEGORY,
                suggestedAction = "",
                priority = 3,
                position = position,
                placement = placement,
                surface = plane?.label.orEmpty(),
                keyframeId = MANUAL_KEYFRAME,
                box2d = emptyList(),
                seenKeyframes = emptyList(),
                kind = ItemKind.STORAGE,
                decision = decision,
            )
            mapLock.withLock {
                markers.show(item, head.translation)
                _state.update { s -> s.copy(map = s.map.copy(items = s.map.items + item)) }
            }
            log("置き場所「$name」を足しました（%.2f m 先、%s）".format(Vector3.distance(head.translation, position), placement))
            if (_state.value.phase == Phase.IDLE) save()
        }
    }

    /** 撮影した画像を空間に出す／隠す */
    fun setPhotosVisible(visible: Boolean) {
        photos.visible = visible
        _state.update { it.copy(photosVisible = visible) }
    }

    /** ラベルにポインターを合わせたら、そのラベルを見つけた写真を強調して線で結ぶ */
    private fun onLabelHover(id: String, entered: Boolean) {
        if (!entered) return photos.highlight(null, null, null)
        val item = _state.value.map.items.firstOrNull { it.id == id } ?: return
        val head = runCatching { ArDevice.getInstance(session).state.value.devicePose.translation }.getOrNull()
        photos.highlight(item.keyframeId, markers.worldPosition(id)?.let { it + Vector3(0f, 0.05f, 0f) }, head)
    }

    /**
     * ラベルを手で直せるか（ポインターでゴースト、ドラッグで奥行き）。片付けのガイド中は切る。
     * listener はガイドが代わりにラベルのタップを受け取るために渡す。
     */
    internal fun setLabelEditing(on: Boolean, listener: ItemMarkers.Listener? = null) {
        if (on) {
            markers.listener = adjuster
        } else {
            adjuster.cancel()
            markers.listener = listener
        }
    }

    fun close() {
        loop?.cancel()
        stopLoop()
        markers.clear()
        photos.dispose()
        countdownDisplay.dispose()
        adjuster.dispose()
        scope.cancel()
    }

    /**
     * AR のラベル（アプリのパネルの外に置く 3D コンテンツ）はホーム空間では表示されないので、フル空間に切り替える。
     * 2026-11-30 の実機スキャンで、ホーム空間のままではラベルが出なかった。
     */
    internal fun enterFullSpace() {
        val scene = session.scene
        if (!watchingCapabilities) {
            watchingCapabilities = true
            scene.addSpatialCapabilitiesChangedListener { log("空間の機能が変わりました: ${it.joinToString()}") }
        }
        log("空間の機能: ${scene.spatialCapabilities.joinToString()}。フル空間に切り替えます")
        runCatching { scene.requestFullSpace() }.onFailure { log("フル空間に切り替えられません: $it") }
    }

    /** ホーム空間に戻す（ラベルは見えなくなる） */
    fun exitFullSpace() {
        runCatching { session.scene.requestHomeSpace() }
    }

    private fun configure(): Boolean {
        fun tryConfigure(depth: DepthEstimationMode) = runCatching {
            session.configure(
                Config.Builder(session.config)
                    .setDeviceTracking(DeviceTrackingMode.SPATIAL)
                    .setPlaneTracking(PlaneTrackingMode.HORIZONTAL_AND_VERTICAL)
                    .setAnchorPersistence(AnchorPersistenceMode.LOCAL)
                    .setDepthEstimation(depth)
                    .build()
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
            val conf = (st.smoothConfidenceMap ?: st.rawConfidenceMap)?.let { c ->
                ByteArray(st.width * st.height).also { c.duplicate().apply { rewind() }.get(it) }
            }
            val f = view.fieldOfView
            DepthSnapshot(st.width, st.height, data, view.pose, f.angleLeft, f.angleRight, f.angleUp, f.angleDown, conf)
        }.onFailure { log("深度を取れません: $it") }.getOrNull()
    }

    /** 前回のラベル・アンカー・保存ファイルを消す */
    private fun clearPrevious() {
        markers.clear()
        photos.clear()
        store.load()?.items?.mapNotNull { it.anchorUuid }?.distinct()?.forEach { uuid ->
            runCatching { Anchor.unpersist(session, UUID.fromString(uuid)) }
        }
        store.clear()
    }

    /**
     * 1枚撮る。発熱を抑えるため、カメラは撮るときだけ開く（開きっぱなしだと 30fps で JPEG を作り続ける）。
     * 頭の姿勢と深度は、画像が届いた直後のものを使う（頭が止まっているときだけ撮るので、ずれは小さい）。
     */
    private suspend fun capture(device: ArDevice) {
        val result = runCatching { CameraStream.open(context).use { it.model to it.nextFrame(timeoutMs = 5_000) } }
            .onFailure { log("撮影に失敗: ${it.message}") }
            .getOrNull() ?: return
        val (cameraModel, frame) = result
        val head = device.state.value.devicePose
        val depth = snapshotDepth()
        val id = nextKeyframeId++
        // Gemini に送るのは縮小版。座標は 0〜1000 の正規化なので、縮小してもカメラモデルはそのまま使える
        val (jpeg, small) = withContext(Dispatchers.Default) {
            val bmp = BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size)
                ?: return@withContext null
            val scaled = ImageUtil.scaleDown(bmp)
            ImageUtil.toJpeg(scaled) to scaled
        } ?: return log("画像をデコードできませんでした")
        // 撮った場所に写真を出し、解析が終わるまで状況を出しておく（カウントダウンのあとも何をしているか分かるように）
        photos.show(id, head, small, "\uD83D\uDCF7${id + 1}  Gemini に送っています…")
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
        val confText = depth?.confidence?.let { c ->
            "、信頼度 " + DepthConfidence.summary(depth.width, depth.height, java.nio.ByteBuffer.wrap(c))
        } ?: ""
        log("${id + 1} 枚目を撮影（${frame.exposure}${if (depth != null) "、深度あり" else ""}$confText）")
        queue.send(Shot(kf, head, jpeg, cameraModel, depth))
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
        val photoId = shot.keyframe.id
        photos.setCaption(photoId, "\uD83D\uDCF7${photoId + 1}  Gemini で解析中…")
        val detected = try {
            gemini().detectItems(shot.jpeg)
        } catch (e: Exception) {
            photos.setCaption(photoId, "\uD83D\uDCF7${photoId + 1}  解析に失敗しました")
            throw e
        }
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
                    kind = if (d.isStorage) ItemKind.STORAGE else ItemKind.CLUTTER,
                    decision = if (d.discard) Decision.DISCARD else Decision.PUT_AWAY,
                )
                val (items, changed) = RoomMapMerger.add(map.items, found)
                if (changed.seenCount == 1) added++
                map = map.copy(items = items)
                markers.show(changed, shot.head.translation)
            }
            val clutter = detected.count { !it.isStorage }
            map = map.copy(keyframes = map.keyframes.map { if (it.id == shot.keyframe.id) it.copy(itemCount = clutter) else it })
            _state.update { it.copy(map = map) }
        }
        val storage = detected.count { it.isStorage }
        photos.setCaption(photoId, "\uD83D\uDCF7${photoId + 1}  物 ${detected.size - storage} 件・置き場所 $storage 件")
        log("${shot.keyframe.id + 1} 枚目: ${detected.size - storage} 件と置き場所 $storage 件を検出（新規 $added 件）")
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

    /**
     * 物の奥行きを手で直す（撮影したときの頭の位置から見て、奥へ +、手前へ -）。
     * ラベルを出し直し、すぐ保存する。
     */
    fun nudgeDepth(id: String, deltaM: Float) {
        val map = _state.value.map
        val item = map.items.firstOrNull { it.id == id } ?: return
        // ラベルの面に垂直な向き（撮影時に物が見えた方向）に動かす
        val pose = markers.worldPose(id) ?: return
        moveItem(id, pose.translation + (pose.rotation * Vector3.Forward) * deltaM)
    }

    /** 物を position へ動かし（手で直した扱い）、ラベルを出し直す。スキャン後のマップならすぐ保存する */
    fun moveItem(id: String, position: Vector3) {
        scope.launch {
            mapLock.withLock {
                val map = _state.value.map
                val item = map.items.firstOrNull { it.id == id } ?: return@withLock
                val moved = item.copy(position = position, placement = Placement.MANUAL)
                val viewer = map.keyframes.firstOrNull { it.id == item.keyframeId }?.headPosition ?: position
                // ラベルの向き（＝奥行きを動かす向き）は変えない
                markers.show(moved, viewer, markers.worldPose(id)?.rotation)
                _state.update { s -> s.copy(map = map.copy(items = map.items.map { if (it.id == id) moved else it })) }
                log("「${item.name}」を手で動かしました（%.2f m）".format(Vector3.distance(item.position, position)))
            }
            if (_state.value.phase == Phase.IDLE) save()
        }
    }

    private suspend fun save() {
        mapLock.withLock {
            var map = _state.value.map
            val persisted = markers.persistAll(PERSIST_TIMEOUT_MS)
            val items = map.items.map { item ->
                val (uuid, local) = persisted[item.id] ?: return@map item.copy(anchorUuid = null, anchorLocalPose = null)
                item.copy(anchorUuid = uuid, anchorLocalPose = local)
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
            log("保存しました: 物 ${items.size} 件（アンカー付き ${items.count { it.anchorUuid != null }} 件、アンカー ${markers.anchorCount} 個）、平面 ${planes.size} 枚")
        }
    }

    companion object {
        private const val TAG = "RoomScanner"
        private const val POLL_MS = 100L
        private const val MAX_LOG_LINES = 30
        private const val PERSIST_TIMEOUT_MS = 5_000L

        /** 人が足した置き場所の keyframeId（撮影画像がない） */
        const val MANUAL_KEYFRAME = -1

        /** provisional: 視線の先に面が見つからないときに置き場所を置く距離（メートル） */
        private const val GAZE_FALLBACK_M = 1.2f

        /** 読み直したアンカーが追跡できるまで待つ時間 */
        private const val ANCHOR_WAIT_MS = 10_000L
        /** provisional: 撮影までのカウントダウン（ミリ秒） */
        private const val COUNTDOWN_MS = 3_000L

        /** provisional: カウントダウン中にこれ以上向きが変わったらやめる（度） */
        private const val COUNTDOWN_MAX_DRIFT_DEG = 8f

        /** 深度の画像を更新する間隔。発熱を抑えるため控えめに */
        private const val PREVIEW_INTERVAL_MS = 1_000L
    }
}
