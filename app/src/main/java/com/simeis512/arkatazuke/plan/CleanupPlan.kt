package com.simeis512.arkatazuke.plan

import com.simeis512.arkatazuke.gemini.PlanDraft
import com.simeis512.arkatazuke.scan.Decision
import com.simeis512.arkatazuke.scan.ItemKind
import com.simeis512.arkatazuke.scan.MappedItem
import com.simeis512.arkatazuke.scan.RoomMap

/**
 * ステップ3: 片付けプラン。部屋マップの物を、順番つきのタスクに並べたもの。
 * タスクは「どの物を（itemIds）、どこへ（destinationId / destination）」。
 */
data class CleanupPlan(
    val summary: String,
    val tasks: List<PlanTask>,
    /** 始める前に用意する物 */
    val preparation: List<PrepItem> = emptyList(),
) {
    val prepDone: Boolean get() = preparation.all { it.done }

    fun withPrepDone(index: Int, done: Boolean): CleanupPlan =
        copy(preparation = preparation.mapIndexed { i, p -> if (i == index) p.copy(done = done) else p })

    /** 次にやるタスク（まだ終わっていない最初のもの）。全部終わっていれば null */
    val nextIndex: Int? get() = tasks.indexOfFirst { !it.done }.takeIf { it >= 0 }

    val doneCount: Int get() = tasks.count { it.done }

    fun withDone(index: Int, done: Boolean): CleanupPlan =
        copy(tasks = tasks.mapIndexed { i, t -> if (i == index) t.copy(done = done) else t })
}

data class PrepItem(val name: String, val note: String, val done: Boolean = false)

data class PlanTask(
    /** 片付ける物（MappedItem.id） */
    val itemIds: List<String>,
    /** 行き先の置き場所（MappedItem.id、kind = STORAGE）。マップにない行き先なら null */
    val destinationId: String?,
    /** 行き先を言葉で */
    val destination: String,
    val title: String,
    val instruction: String,
    val minutes: Int,
    val done: Boolean = false,
)

/**
 * Gemini に渡す部屋マップの一覧を作る。物の ID（UUID）は長くて写し間違えやすいので、
 * 片付ける物は i1, i2 …、置き場所は s1, s2 … の短い ID にして渡す。
 */
class PlanPrompt private constructor(
    val text: String,
    /** 短い ID → MappedItem.id */
    val ids: Map<String, String>,
) {
    companion object {
        fun build(map: RoomMap): PlanPrompt {
            val ids = mutableMapOf<String, String>()
            val clutter = map.items.filter { it.kind == ItemKind.CLUTTER && it.decision != Decision.SKIP }
            val storage = map.items.filter { it.kind == ItemKind.STORAGE && it.decision != Decision.SKIP }
            val text = buildString {
                appendLine(INSTRUCTIONS)
                appendLine()
                appendLine("## 片付けが必要な物")
                clutter.forEachIndexed { i, item ->
                    val id = "i${i + 1}"
                    ids[id] = item.id
                    val what = if (item.decision == Decision.DISCARD) "捨てる" else "しまう"
                    appendLine("$id: ${item.name}（${item.category}）【$what】優先度${item.priority}、${where(item)}、提案「${item.suggestedAction}」")
                }
                appendLine()
                appendLine("## 置き場所（行き先の候補）")
                if (storage.isEmpty()) appendLine("（見つかっていません。行き先は言葉で書いてください）")
                storage.forEachIndexed { i, item ->
                    val id = "s${i + 1}"
                    ids[id] = item.id
                    val role = if (item.decision == Decision.DISCARD) "捨てる所" else "しまう所"
                    appendLine("$id: ${item.name}【$role】、${where(item)}")
                }
                if (map.planes.isNotEmpty()) {
                    appendLine()
                    appendLine("## 部屋の面（広さの手がかり）")
                    map.planes.forEach { p ->
                        appendLine("${p.label}: 中心 ${vec(p.center.x, p.center.y, p.center.z)}、${fmt(p.widthM)}×${fmt(p.depthM)}m")
                    }
                }
            }
            return PlanPrompt(text, ids)
        }

        private fun where(item: MappedItem): String {
            val p = item.position
            val surface = item.surface.takeIf { it.isNotBlank() && it != "UNKNOWN" }?.let { "面 $it、" } ?: ""
            return "${surface}位置 ${vec(p.x, p.y, p.z)}"
        }

        private fun vec(x: Float, y: Float, z: Float) = "(${fmt(x)}, ${fmt(y)}, ${fmt(z)})"
        private fun fmt(v: Float) = "%.2f".format(java.util.Locale.ROOT, v)

        val INSTRUCTIONS = """
            あなたは部屋の片付けのコーチです。部屋をスキャンして見つけた「片付けが必要な物」と「置き場所」の一覧から、
            順番つきの片付けプランを作ってください。AR グラスで、タスクを1つずつ「次はこれをここへ」と案内します。
            - 物ごとに【しまう】か【捨てる】かは人が決めてある。【捨てる】物は【捨てる所】へ、【しまう】物は【しまう所】から行き先を選ぶ
            - 1つのタスクは「どの物を（item_ids）、どこへ（destination_id）」。同じ行き先へ運ぶ近くの物は、4個までなら1つのタスクにまとめてよい
            - 順番: まずゴミを捨てる。次に床の物（通り道を空ける）。近い物は続けて片付け、歩く距離が短くなるように。優先度1は早めに
            - destination_id は置き場所の一覧（s で始まる ID）から選ぶ。合う置き場所がなければ空文字にし、destination に行き先を言葉で書く（例: キッチンのシンク）
            - 片付けが必要な物（i で始まる ID）は、すべてどれか1つのタスクに入れる
            - title は15文字以内の短い指示（例: 服を洗濯かごへ）、instruction は1〜2文、minutes はおおよその分数
            - 座標はメートルで、y が上
            - preparation には、片付けを始める前に用意しておく物を3〜8個挙げる。捨てる物の種類と量に合わせたゴミ袋（燃える・資源など、大きさと枚数）、
              段ボールをまとめる紐、軍手、掃除用品（ほこりが出そうなら）、行き先が決まらない物を入れる仮置きの箱など。
              片付けが苦手な人でもすぐ用意できるよう、具体的に短く書く
        """.trimIndent()
    }
}

/** Gemini の返したプランを確かめて、マップの物の ID に直す */
object PlanBuilder {
    /**
     * - 知らない ID と、2つ目以降のタスクに出てきた物は捨てる
     * - 行き先は置き場所（STORAGE）の ID のときだけ使う
     * - 今回は対象外（SKIP）にした物は入れない
     * - 物がなくなったタスクは捨てる
     * - どのタスクにも入らなかった物は、優先度順に1つずつのタスクとして最後に足す
     */
    fun build(draft: PlanDraft, ids: Map<String, String>, map: RoomMap): CleanupPlan {
        val byId = map.items.associateBy { it.id }
        val used = mutableSetOf<String>()
        val tasks = draft.tasks.mapNotNull { d ->
            val items = d.itemIds.mapNotNull { ids[it.trim()] }
                .filter { byId[it]?.kind == ItemKind.CLUTTER && byId[it]?.decision != Decision.SKIP && used.add(it) }
            if (items.isEmpty()) return@mapNotNull null
            val dest = ids[d.destinationId.trim()]?.takeIf { byId[it]?.kind == ItemKind.STORAGE }
            PlanTask(
                itemIds = items,
                destinationId = dest,
                destination = d.destination.ifBlank { dest?.let { byId[it]?.name }.orEmpty() },
                title = d.title.ifBlank { items.joinToString("、") { byId[it]?.name.orEmpty() } },
                instruction = d.instruction,
                minutes = d.minutes.coerceIn(1, 60),
            )
        }
        val left = map.items.filter { it.kind == ItemKind.CLUTTER && it.decision != Decision.SKIP && it.id !in used }
            .sortedBy { it.priority }
        val extra = left.map {
            PlanTask(
                itemIds = listOf(it.id),
                destinationId = null,
                destination = "",
                title = it.name,
                instruction = it.suggestedAction,
                minutes = 1,
            )
        }
        return CleanupPlan(draft.summary, tasks + extra, draft.preparation.map { PrepItem(it.first, it.second) })
    }
}
