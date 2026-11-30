package com.simeis512.arkatazuke.scan

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.widget.TextView
import androidx.xr.arcore.Anchor
import androidx.xr.arcore.AnchorCreateSuccess
import androidx.xr.runtime.Session
import androidx.xr.runtime.math.FloatSize2d
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Ray
import androidx.xr.runtime.math.Vector3
import androidx.xr.scenecore.AnchorSpace
import androidx.xr.scenecore.Entity
import androidx.xr.scenecore.EntityMoveListener
import androidx.xr.scenecore.MovableComponent
import androidx.xr.scenecore.PanelEntity
import java.util.UUID

/**
 * 見つけた物の場所に、名前を書いた小さなラベルを AR で浮かべる。
 *
 * AURA ではアプリが同時に持てるアンカーが 16 個ほどしかない（2026-11-30 の実機ログで
 * AnchorCreateResourcesExhausted）。そこで物ごとではなく、近くの物どうしで1つのアンカーを共有し、
 * ラベルはアンカーからの相対位置に置く。
 */
class ItemMarkers(
    private val session: Session,
    private val onError: (String) -> Unit = { Log.w(TAG, it) },
) {
    /** ラベルへの操作を受け取る */
    interface Listener {
        /** ポインターがラベルに乗った（entered = true）／離れた */
        fun onHover(id: String, entered: Boolean)

        /** ラベルがタップされた */
        fun onTap(id: String)

        /** ラベルのドラッグが始まった・動いた・終わった。ray は入力（ポインター）の光線 */
        fun onDragStart(id: String, ray: Ray)
        fun onDragUpdate(id: String, ray: Ray)
        fun onDragEnd(id: String, ray: Ray)
    }

    var listener: Listener? = null

    /** listener とは別に、ポインターがラベルに乗った／離れたことを知らせる（撮影画像との結びつきを見せる） */
    var hoverObserver: ((id: String, entered: Boolean) -> Unit)? = null

    /** 共有するアンカー1つ。永続化したら uuid が入る */
    private class SharedAnchor(val anchor: Anchor, val space: AnchorSpace, var uuid: UUID? = null)

    private class Marker(val anchor: SharedAnchor, val panel: PanelEntity, val view: TextView, val item: MappedItem)

    /** ラベルの見た目。ステップ3のガイドで、今の物・行き先・あとの物を見分けられるようにする */
    enum class Look {
        /** スキャン中の見た目（優先度の色） */
        NORMAL,

        /** 今片付ける物（大きく黄色） */
        CURRENT,

        /** 今の物の行き先（緑） */
        DESTINATION,

        /** あとで片付ける物（薄く） */
        DIMMED,

        /** 片付け終わった物（出さない） */
        HIDDEN,
    }

    private val anchors = mutableListOf<SharedAnchor>()
    private val markers = mutableMapOf<String, Marker>()

    /** 物ごとの見た目と、ラベルに添える一言。ラベルを出し直しても保つ */
    private val looks = mutableMapOf<String, Pair<Look, String?>>()

    val anchorCount: Int get() = anchors.size

    /** すべてのアンカーが追跡できている（読み直したアンカーの位置が決まった） */
    val anchorsTracking: Boolean
        get() = anchors.all { it.anchor.state.value.trackingState == androidx.xr.arcore.TrackingState.TRACKING }

    /** 調査用: アンカーごとの追跡状態と位置 */
    fun describeAnchors(): String = anchors.joinToString(" / ") { a ->
        val st = a.anchor.state.value
        val p = st.pose.translation
        "${st.trackingState} (%.2f, %.2f, %.2f)".format(p.x, p.y, p.z)
    }

    /**
     * 物の位置にラベルを出す（すでにあれば出し直す）。近くのアンカーを使い、なければ作る。
     * ラベルは viewer（撮ったときの頭の位置）の方を向く。rotation を渡せばその向きのままにする
     */
    fun show(item: MappedItem, viewer: Vector3, rotation: Quaternion? = null) {
        remove(item.id)
        val shared = nearestAnchor(item.position) ?: createAnchor(item.position) ?: return
        val world = rotation?.let { Pose(item.position, it) } ?: facingPose(item.position, viewer)
        val local = shared.anchor.state.value.pose.inverse compose world
        attachPanel(item, shared, local)
    }

    /** 保存してあったアンカーを読み直し、その相対位置にラベルを出す（前回のマップを開いたとき） */
    fun restore(item: MappedItem): Boolean {
        val uuid = item.anchorUuid?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return false
        val local = item.anchorLocalPose ?: return false
        val shared = anchors.firstOrNull { it.uuid == uuid } ?: run {
            val anchor = (runCatching { Anchor.load(session, uuid) }.getOrNull() as? AnchorCreateSuccess)?.anchor
                ?: return false
            SharedAnchor(anchor, AnchorSpace.create(session, anchor), uuid).also { anchors += it }
        }
        remove(item.id)
        attachPanel(item, shared, local)
        return true
    }

    /**
     * 使っているアンカーを永続化し、物ごとに「どのアンカーの、どこにあるか」を返す。
     * 返り値: 物の id → (UUID, アンカーから見たラベルの姿勢)
     */
    suspend fun persistAll(timeoutMs: Long): Map<String, Pair<String, Pose>> {
        for (a in anchors) {
            if (a.uuid != null) continue
            a.uuid = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
                runCatching { a.anchor.persist() }.onFailure { onError("アンカーを保存できません: $it") }.getOrNull()
            }
            if (a.uuid == null) onError("アンカーの保存に失敗しました")
        }
        return markers.mapNotNull { (id, m) ->
            val uuid = m.anchor.uuid ?: return@mapNotNull null
            id to (uuid.toString() to m.panel.getPose().let { Pose(it.translation - LABEL_LIFT, it.rotation) })
        }.toMap()
    }

    /** ラベルが今指している物の位置と、ラベルの向き（ARCore の空間）。ラベルがなければ null */
    fun worldPose(id: String): Pose? {
        val m = markers[id] ?: return null
        val local = m.panel.getPose()
        return m.anchor.anchor.state.value.pose compose Pose(local.translation - LABEL_LIFT, local.rotation)
    }

    fun worldPosition(id: String): Vector3? = worldPose(id)?.translation

    /** ドラッグ中などに、ラベルだけを position（物の位置、ARCore の空間）へ動かす。向きとマップは変えない */
    fun placeLabelAt(id: String, position: Vector3) {
        val m = markers[id] ?: return
        val rotation = worldPose(id)?.rotation ?: return
        val local = m.anchor.anchor.state.value.pose.inverse compose Pose(position, rotation)
        m.panel.setPose(Pose(local.translation + LABEL_LIFT, local.rotation))
    }

    fun remove(id: String) {
        markers.remove(id)?.panel?.let { runCatching { it.parent = null } }
    }

    /** ラベルの見た目を変える。note は今の物に添える一言（行き先など） */
    fun setLook(id: String, look: Look, note: String? = null) {
        looks[id] = look to note
        markers[id]?.let { applyLook(it, look, note) }
    }

    /** 物の情報（扱いなど）が変わったので、ラベルの文字と色を描き直す */
    fun updateItem(item: MappedItem) {
        val m = markers[item.id] ?: return
        val updated = Marker(m.anchor, m.panel, m.view, item)
        markers[item.id] = updated
        val (look, note) = looks[item.id] ?: (Look.NORMAL to null)
        applyLook(updated, look, note)
    }

    /** すべてのラベルをスキャン中の見た目に戻す */
    fun resetLooks() {
        looks.clear()
        markers.values.forEach { applyLook(it, Look.NORMAL, null) }
    }

    fun clear() {
        looks.clear()
        // 終了時はセッション側で先に破棄されていることがあるので、失敗しても続ける
        markers.values.forEach { runCatching { it.panel.parent = null } }
        markers.clear()
        anchors.forEach {
            // AnchorSpace は parent を変えられない（UnsupportedOperationException）ので、隠してアンカーを外すだけにする
            runCatching { it.space.setEnabled(false) }
            runCatching { it.anchor.detach() }
        }
        anchors.clear()
    }

    private fun nearestAnchor(position: Vector3): SharedAnchor? =
        anchors.map { it to Vector3.distance(it.anchor.state.value.pose.translation, position) }
            .filter { it.second <= SHARE_RADIUS_M }
            .minByOrNull { it.second }?.first

    private fun createAnchor(position: Vector3): SharedAnchor? {
        val result = runCatching { Anchor.create(session, Pose(position)) }
        val anchor = (result.getOrNull() as? AnchorCreateSuccess)?.anchor
        if (anchor == null) {
            val why = result.exceptionOrNull()?.toString() ?: result.getOrNull()?.javaClass?.simpleName
            onError("アンカーを作れません: $why（アンカー ${anchors.size} 個）")
            // 作れないときは一番近いアンカーで代用する（少し遠くてもラベルは正しい位置に出る）
            return anchors.minByOrNull { Vector3.distance(it.anchor.state.value.pose.translation, position) }
        }
        return SharedAnchor(anchor, AnchorSpace.create(session, anchor)).also { anchors += it }
    }

    private fun attachPanel(item: MappedItem, shared: SharedAnchor, local: Pose) {
        runCatching {
            val view = labelView(item)
            val panel = PanelEntity.create(
                session = session,
                view = view,
                dimensions = FloatSize2d(LABEL_WIDTH_M, LABEL_HEIGHT_M),
                name = "marker-${item.id}",
                pose = Pose(local.translation + LABEL_LIFT, local.rotation),
                parent = shared.space,
            )
            val marker = Marker(shared, panel, view, item)
            markers[item.id] = marker
            enableInteraction(item.id, panel)
            looks[item.id]?.let { (look, note) -> applyLook(marker, look, note) }
        }.onFailure { onError("「${item.name}」のラベルを出せません: $it") }
    }

    /** ドラッグで動かせるようにし、離したら新しい位置を知らせる */
    /**
     * ドラッグを受け取る。位置はシステムに任せず（自由に動いてしまうので）、Listener が奥行きだけ動かす。
     */
    private fun enableInteraction(id: String, panel: PanelEntity) {
        val movable = MovableComponent.createCustomMovable(session, scaleInZ = false, executor = null, object : EntityMoveListener {
            override fun onMoveStart(entity: Entity, initialInputRay: Ray, initialPose: Pose, initialScale: Float, initialParent: Entity) {
                listener?.onDragStart(id, initialInputRay)
            }

            override fun onMoveUpdate(entity: Entity, currentInputRay: Ray, currentPose: Pose, currentScale: Float) {
                listener?.onDragUpdate(id, currentInputRay)
            }

            override fun onMoveEnd(entity: Entity, finalInputRay: Ray, finalPose: Pose, finalScale: Float, updatedParent: Entity?) {
                listener?.onDragEnd(id, finalInputRay)
            }
        })
        if (!panel.addComponent(movable)) onError("ラベルをドラッグできるようにできません")
    }

    private fun labelView(item: MappedItem): TextView {
        val context = session.context
        return TextView(context).apply {
            setOnHoverListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_HOVER_ENTER -> {
                        listener?.onHover(item.id, true)
                        hoverObserver?.invoke(item.id, true)
                    }
                    MotionEvent.ACTION_HOVER_EXIT -> {
                        listener?.onHover(item.id, false)
                        hoverObserver?.invoke(item.id, false)
                    }
                }
                false
            }
            setOnClickListener { listener?.onTap(item.id) }
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            style(this, item, Look.NORMAL, null)
        }
    }

    private fun applyLook(m: Marker, look: Look, note: String?) {
        m.panel.setEnabled(look != Look.HIDDEN)
        val size = if (look == Look.CURRENT && note != null) FloatSize2d(LABEL_WIDTH_M * 1.4f, LABEL_HEIGHT_M * 2.2f)
        else if (look == Look.CURRENT || look == Look.DESTINATION) FloatSize2d(LABEL_WIDTH_M * 1.4f, LABEL_HEIGHT_M * 1.4f)
        else FloatSize2d(LABEL_WIDTH_M, LABEL_HEIGHT_M)
        runCatching { m.panel.size = size }
        style(m.view, m.item, look, note)
    }

    private fun style(view: TextView, item: MappedItem, look: Look, note: String?) {
        val storage = item.kind == ItemKind.STORAGE
        val discard = item.decision == Decision.DISCARD
        val skip = item.decision == Decision.SKIP
        val name = when {
            storage && discard -> "捨て場: ${item.name}"
            storage -> "置き場: ${item.name}"
            discard -> "\uD83D\uDDD1 ${item.name}"
            else -> item.name
        }
        val photo = if (item.keyframeId >= 0) "  \uD83D\uDCF7${item.keyframeId + 1}" else ""
        view.text = when (look) {
            Look.CURRENT -> "▶ ${item.name}" + (note?.let { "\n$it" } ?: "")
            Look.DESTINATION -> "ここへ: ${item.name}"
            Look.DIMMED -> name
            else -> (if (storage) name else "${item.priority}. $name") +
                (if (skip) "（対象外）" else "") +
                (if (item.placement == Placement.ESTIMATED) "（位置は推定）" else "") +
                // どの撮影画像で見つけたか（空間に浮かべた写真の番号）
                photo
        }
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (look == Look.CURRENT || look == Look.DESTINATION) 26f else 22f)
        view.setTextColor(if (look == Look.CURRENT) Color.BLACK else Color.WHITE)
        view.background = GradientDrawable().apply {
            cornerRadius = 24f
            setColor(
                when {
                    look == Look.CURRENT -> Color.argb(240, 255, 214, 0)
                    look == Look.DESTINATION -> Color.argb(240, 30, 160, 70)
                    look == Look.DIMMED || skip -> Color.argb(110, 70, 70, 70)
                    storage && discard -> Color.argb(220, 120, 80, 50)
                    storage -> Color.argb(200, 30, 130, 70)
                    discard -> Color.argb(230, 100, 90, 85)
                    item.priority == 1 -> Color.argb(230, 200, 40, 40)
                    item.priority == 2 -> Color.argb(230, 200, 120, 20)
                    else -> Color.argb(230, 40, 110, 200)
                }
            )
        }
    }

    companion object {
        private const val TAG = "ItemMarkers"
        private const val LABEL_WIDTH_M = 0.24f
        private const val LABEL_HEIGHT_M = 0.06f

        /** ラベルを物の少し上に浮かせる */
        private val LABEL_LIFT = Vector3(0f, 0.08f, 0f)

        /**
         * provisional: この距離以内の物は同じアンカーを使う（メートル）。
         * アンカーの上限（約16個）に収まり、アンカーから離れすぎて位置がずれないくらい。
         */
        const val SHARE_RADIUS_M = 1.2f

        /**
         * position に置き、viewer の方を向く姿勢（パネルの表 +Z を viewer へ向ける）。
         * viewer は物を撮ったときの頭の位置。ラベルの面に垂直な向き（+Z の逆）が、
         * その写真の中で物が見えた方向になり、奥行きを直すときはこの向きにだけ動かす。
         */
        fun facingPose(position: Vector3, viewer: Vector3): Pose {
            val toViewer = viewer - position
            val rotation = if (toViewer.lengthSquared < 1e-6f) Quaternion.Identity
            else Quaternion.fromLookTowards(toViewer.toNormalized(), Vector3.Up)
            return Pose(position, rotation)
        }
    }
}
