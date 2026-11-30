package com.simeis512.arkatazuke.plan

import android.content.Context
import android.graphics.Color
import android.util.Log
import androidx.xr.arcore.ArDevice
import androidx.xr.arcore.TrackingState
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import com.simeis512.arkatazuke.gemini.GeminiClient
import com.simeis512.arkatazuke.scan.Decision
import com.simeis512.arkatazuke.scan.FloatingText
import com.simeis512.arkatazuke.scan.ItemKind
import com.simeis512.arkatazuke.scan.ItemMarkers
import com.simeis512.arkatazuke.scan.MappedItem
import com.simeis512.arkatazuke.scan.RayLine
import com.simeis512.arkatazuke.scan.RoomMap
import com.simeis512.arkatazuke.scan.RoomMapStore
import com.simeis512.arkatazuke.scan.RoomScanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.sin

/**
 * ステップ3: 片付けプランを作り、AR で「次はこれをここへ」と案内する。
 *
 * - プラン: 部屋マップの一覧を文字で Gemini に渡し、順番つきのタスクを受け取る（PlanPrompt / PlanBuilder）
 * - ガイド: 今のタスクの物のラベルを黄色く大きくし、行き先の置き場所を緑にして、物から行き先へ線を引く。
 *   ほかの物は薄くし、終わった物は消す。物が視界の外にあるときは、目の前に向きを示す矢印を出す。
 *   物の上の「✓ できた」をタップするか、パネルの「できた」で次のタスクへ進む。
 *
 * ラベルは部屋スキャン（RoomScanner）のものをそのまま使う。
 */
class CleanupGuide(
    context: Context,
    private val session: Session,
    private val scanner: RoomScanner,
    private val gemini: () -> GeminiClient,
) {
    data class State(
        val plan: CleanupPlan? = null,
        /** ガイドしているタスクの番号 */
        val current: Int? = null,
        val guiding: Boolean = false,
        /** Gemini がプランを作っている */
        val planning: Boolean = false,
        val message: String? = null,
        val error: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mapStore = RoomMapStore(context)
    private val planStore = PlanStore(mapStore)
    private val markers: ItemMarkers get() = scanner.markers

    /** 背景なしの黄色い矢印（物のラベルの黄色と同じ色） */
    private val arrow = FloatingText(session, ARROW_SIZE_M, ARROW_SIZE_M, 56f, Color.TRANSPARENT, Color.rgb(255, 214, 0))
    private val doneButton = FloatingText(session, 0.17f, 0.06f, 22f, Color.argb(235, 30, 150, 70))
    private val lines = mutableListOf<RayLine>()
    private var loop: Job? = null
    private var photosWereVisible = false

    /** ガイド中のラベルへの操作。今の物のラベルをタップしたら「できた」 */
    private val labelTaps = object : ItemMarkers.Listener {
        override fun onHover(id: String, entered: Boolean) {}
        override fun onTap(id: String) = tapped(id)
        override fun onDragStart(id: String, ray: androidx.xr.runtime.math.Ray) {}
        override fun onDragUpdate(id: String, ray: androidx.xr.runtime.math.Ray) {}
        override fun onDragEnd(id: String, ray: androidx.xr.runtime.math.Ray) = tapped(id)
    }

    private fun tapped(id: String) {
        val s = _state.value
        val task = s.current?.let { s.plan?.tasks?.getOrNull(it) } ?: return
        if (id in task.itemIds) complete()
    }

    init {
        doneButton.onClick = { complete() }
        _state.value = State(plan = planStore.load())
    }

    /** プランを作り直す前に読み込み直す（新しいスキャンでフォルダが消えたときなど） */
    fun refresh() {
        if (_state.value.planning || _state.value.guiding) return
        _state.update { it.copy(plan = planStore.load()) }
    }

    /** 今のマップから Gemini に片付けプランを作らせる */
    fun makePlan() {
        if (_state.value.planning) return
        if (scanner.state.value.running) return fail("スキャン中はプランを作れません。先に「終了して保存」を押してください")
        val map = currentMap() ?: return fail("保存されたマップがありません。先に「部屋スキャン」で部屋をスキャンしてください")
        if (map.items.none { it.kind == ItemKind.CLUTTER && it.decision != Decision.SKIP }) return fail("片付ける物がありません（すべて対象外になっています）")
        stopGuide()
        _state.update { it.copy(planning = true, error = null, message = "Gemini がプランを作っています…") }
        scope.launch {
            try {
                val prompt = PlanPrompt.build(map)
                Log.d(TAG, prompt.text)
                val draft = gemini().makePlan(prompt.text)
                val plan = PlanBuilder.build(draft, prompt.ids, map)
                withContext(Dispatchers.IO) { planStore.save(plan) }
                _state.update { it.copy(plan = plan, current = null, message = "プランができました（${plan.tasks.size} 個のタスク）") }
            } catch (e: Exception) {
                _state.update { it.copy(error = "プランを作れません: ${e.message}", message = null) }
            } finally {
                _state.update { it.copy(planning = false) }
            }
        }
    }

    /** AR のガイドを始める。ラベルが出ていなければ保存したマップから出し直す */
    fun startGuide(index: Int? = null) {
        val plan = _state.value.plan ?: return fail("先にプランを作ってください")
        if (scanner.state.value.running) return fail("スキャン中はガイドできません。先に「終了して保存」を押してください")
        if (scanner.state.value.map.items.isEmpty()) scanner.loadPrevious() else scanner.enterFullSpace()
        val current = index ?: plan.nextIndex
        _state.update { it.copy(guiding = true, current = current, error = null, message = null) }
        applyLooks()
        // ガイド中はラベルを直さない（ゴーストを出さない）。今の物のラベルのタップで「できた」にする
        scanner.setLabelEditing(false, labelTaps)
        // 片付け中は撮影した画像を出さない（視界がうるさくなる）。止めたら元に戻す
        photosWereVisible = scanner.state.value.photosVisible
        scanner.setPhotosVisible(false)
        if (loop == null) loop = scope.launch { guideLoop() }
        if (current == null) finish()
    }

    fun stopGuide() {
        loop?.cancel()
        loop = null
        hideOverlays()
        markers.resetLooks()
        scanner.setLabelEditing(true)
        if (photosWereVisible) scanner.setPhotosVisible(true)
        _state.update { it.copy(guiding = false) }
    }

    /** 今のタスクを終わりにして、次のタスクへ */
    fun complete() {
        val s = _state.value
        val plan = s.plan ?: return
        val index = s.current ?: return
        val updated = plan.withDone(index, true)
        save(updated)
        val next = nextAfter(updated, index)
        _state.update { it.copy(plan = updated, current = next, message = "「${plan.tasks[index].title}」できました！") }
        if (next == null) finish() else if (s.guiding) applyLooks()
    }

    /** 準備リストのチェックを付け外しする */
    fun togglePrep(index: Int) {
        val plan = _state.value.plan ?: return
        val p = plan.preparation.getOrNull(index) ?: return
        val updated = plan.withPrepDone(index, !p.done)
        save(updated)
        _state.update { it.copy(plan = updated) }
    }

    /** 今のタスクを飛ばして、次のまだのタスクへ */
    fun skip() {
        val s = _state.value
        val plan = s.plan ?: return
        val index = s.current ?: return
        select(nextAfter(plan, index)?.takeIf { it != index } ?: return)
    }

    /** 一覧で選んだタスクをガイドする（終わったタスクなら、まだに戻す） */
    fun select(index: Int) {
        val plan = _state.value.plan ?: return
        if (index !in plan.tasks.indices) return
        val updated = if (plan.tasks[index].done) plan.withDone(index, false).also { save(it) } else plan
        _state.update { it.copy(plan = updated, current = index, message = null) }
        if (_state.value.guiding) applyLooks() else startGuide(index)
    }

    fun close() {
        stopGuide()
        arrow.dispose()
        doneButton.dispose()
        lines.forEach { it.dispose() }
        lines.clear()
        scope.cancel()
    }

    private fun finish() {
        hideOverlays()
        val plan = _state.value.plan ?: return
        plan.tasks.flatMap { it.itemIds }.forEach { markers.setLook(it, ItemMarkers.Look.HIDDEN) }
        _state.update { it.copy(current = null, message = "全部終わりました！おつかれさまでした") }
    }

    private fun fail(message: String) {
        _state.update { it.copy(error = message) }
    }

    private fun save(plan: CleanupPlan) {
        scope.launch(Dispatchers.IO) { runCatching { planStore.save(plan) } }
    }

    /** index のあとのまだのタスク（最後まで行ったら最初から探す） */
    private fun nextAfter(plan: CleanupPlan, index: Int): Int? {
        val n = plan.tasks.size
        return (1..n).map { (index + it) % n }.firstOrNull { !plan.tasks[it].done }
    }

    private fun currentMap(): RoomMap? =
        scanner.state.value.map.takeIf { it.items.isNotEmpty() } ?: runCatching { mapStore.load() }.getOrNull()

    private fun itemsById(): Map<String, MappedItem> = (currentMap()?.items ?: emptyList()).associateBy { it.id }

    /** ラベルの見た目を、今のタスクに合わせる */
    private fun applyLooks() {
        val s = _state.value
        val plan = s.plan ?: return
        val task = s.current?.let { plan.tasks.getOrNull(it) }
        val items = itemsById()
        val done = plan.tasks.filter { it.done }.flatMap { it.itemIds }.toSet()
        val planned = plan.tasks.flatMap { it.itemIds }.toSet()
        for (item in items.values) {
            val look = when {
                task != null && item.id in task.itemIds -> ItemMarkers.Look.CURRENT
                task != null && item.id == task.destinationId -> ItemMarkers.Look.DESTINATION
                item.id in done -> ItemMarkers.Look.HIDDEN
                // 対象外にした物はガイド中は出さない
                item.kind == ItemKind.CLUTTER && item.id !in planned -> ItemMarkers.Look.HIDDEN
                else -> ItemMarkers.Look.DIMMED
            }
            val note = if (look == ItemMarkers.Look.CURRENT) task?.destination?.takeIf { it.isNotBlank() }?.let { "→ ${it}へ" } else null
            markers.setLook(item.id, look, note)
        }
        hideOverlays()
    }

    private fun hideOverlays() {
        arrow.hide()
        doneButton.hide()
        lines.forEach { it.hide() }
    }

    private fun positionOf(id: String, items: Map<String, MappedItem>): Vector3? =
        markers.worldPosition(id) ?: items[id]?.position

    /**
     * 頭の動きに合わせて矢印を動かし、ときどき線とボタンを置き直す。
     * 矢印は頭に付いて見えるよう短い間隔で動かす。線とボタンは部屋に置く物なので、ゆっくりでよい。
     */
    private suspend fun guideLoop() {
        val device = ArDevice.getInstance(session)
        var lastPlaced = 0L
        var lastTask: Int? = -1
        while (currentCoroutineContext().isActive) {
            delay(ARROW_INTERVAL_MS)
            // スキャンを始めたらラベルが作り直されるので、ガイドはやめる
            if (scanner.state.value.running) return stopGuide()
            val s = _state.value
            val task = s.current?.let { s.plan?.tasks?.getOrNull(it) }
            val d = device.state.value
            if (task == null || d.trackingState != TrackingState.TRACKING) {
                hideOverlays()
                continue
            }
            val head = d.devicePose
            val items = itemsById()
            val targets = task.itemIds.mapNotNull { positionOf(it, items) }
            val target = targets.minByOrNull { Vector3.distance(it, head.translation) } ?: continue
            updateArrow(head, target)

            val now = System.currentTimeMillis()
            if (now - lastPlaced >= PLACE_INTERVAL_MS || lastTask != s.current) {
                lastPlaced = now
                lastTask = s.current
                val dest = task.destinationId?.let { positionOf(it, items) }
                updateLines(targets, dest, head.translation)
                doneButton.show(ItemMarkers.facingPose(target + DONE_LIFT, head.translation), "✓ できた")
            }
        }
    }

    private fun updateArrow(head: Pose, target: Vector3) {
        val angle = GuideMath.arrowAngleDeg(head, target) ?: return arrow.hide()
        val rad = Math.toRadians(angle.toDouble())
        val offset = Vector3(
            (cos(rad) * ARROW_RADIUS_M).toFloat(),
            (sin(rad) * ARROW_RADIUS_M).toFloat(),
            -ARROW_DISTANCE_M,
        )
        // 「➜」は右向きなので、画面の奥を軸に angle だけ回す
        arrow.show(head compose Pose(offset, Quaternion.fromAxisAngle(Vector3.Backward, angle)), "➜")
    }

    /** 物から行き先へ線を引く（行き先がマップになければ線は出さない） */
    private fun updateLines(items: List<Vector3>, dest: Vector3?, head: Vector3) {
        val count = if (dest == null) 0 else items.size
        while (lines.size < count) lines += RayLine(session, Color.argb(220, 255, 214, 0), LINE_WIDTH_M)
        lines.forEachIndexed { i, line ->
            if (i < count && dest != null) line.show(items[i] + LINE_LIFT, dest + LINE_LIFT, head) else line.hide()
        }
    }

    companion object {
        private const val TAG = "CleanupGuide"

        /** 矢印を動かす間隔（ミリ秒）。頭に付いて見えるよう短く */
        private const val ARROW_INTERVAL_MS = 33L

        /** 線とボタンを置き直す間隔（ミリ秒） */
        private const val PLACE_INTERVAL_MS = 1_000L

        /** provisional: 矢印を出す位置。目の前 0.8m、中心から 0.14m（視線から約10度）ずらす */
        private const val ARROW_DISTANCE_M = 0.8f
        private const val ARROW_RADIUS_M = 0.14f
        private const val ARROW_SIZE_M = 0.08f

        private const val LINE_WIDTH_M = 0.012f

        /** 線はラベルの高さあたりで結ぶ（物の中に埋もれないように） */
        private val LINE_LIFT = Vector3(0f, 0.08f, 0f)

        /** 「✓ できた」は物のラベルの上に出す */
        private val DONE_LIFT = Vector3(0f, 0.22f, 0f)
    }
}
