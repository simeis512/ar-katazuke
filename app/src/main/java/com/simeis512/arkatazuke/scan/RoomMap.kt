package com.simeis512.arkatazuke.scan

import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3

/**
 * 部屋スキャンの結果。「どこに何が散らかっているか」を ARCore の空間の座標つきで持つ。
 * ステップ3ではこの位置（とアンカー）を使って AR で物を指し示す。
 */
data class RoomMap(
    val items: List<MappedItem> = emptyList(),
    val keyframes: List<Keyframe> = emptyList(),
    val planes: List<PlaneSummary> = emptyList(),
)

/** 散らかっている物1つ */
data class MappedItem(
    val id: String,
    val name: String,
    val category: String,
    val suggestedAction: String,
    /** 1 = すぐ, 3 = 後回し */
    val priority: Int,
    /** ARCore の空間での位置（メートル） */
    val position: Vector3,
    /** 位置の決め方 */
    val placement: Placement,
    /** 乗っている面のラベル（FLOOR、TABLE など。分からなければ空） */
    val surface: String,
    /** 永続化したアンカーの UUID（あれば）。アプリを開き直しても同じ場所を指せる */
    val anchorUuid: String? = null,
    /** アンカーから見たラベルの姿勢（近くの物どうしでアンカーを共有するため） */
    val anchorLocalPose: Pose? = null,
    /** 見つけた撮影画像 */
    val keyframeId: Int,
    /** 撮影画像内の枠 [ymin, xmin, ymax, xmax]（0〜1000） */
    val box2d: List<Int>,
    /** 何枚の撮影画像で見つかったか */
    val seenCount: Int = 1,
    /** 見つかった撮影画像の ID。同じ画像の中の物どうしはまとめない */
    val seenKeyframes: List<Int> = listOf(keyframeId),
    /** 片付ける物か、片付け先（収納・置き場所）か */
    val kind: ItemKind = ItemKind.CLUTTER,
    /**
     * どうするか。物なら「しまう／捨てる／今回は対象外」、置き場所なら「しまう所／捨てる所（ゴミ袋・ゴミ箱）／使わない」。
     * スキャンのときに Gemini が仮に決め、片付けプランの画面で人が直す。
     */
    val decision: Decision = Decision.PUT_AWAY,
)

enum class Decision {
    PUT_AWAY,
    DISCARD,
    SKIP;

    companion object {
        /** 置き場所の名前から、捨てる所かどうかを推す（kind や decision のない古いマップ用） */
        fun guessForPlace(name: String): Decision =
            if (listOf("ゴミ", "ごみ", "ゴミ箱", "ごみ箱", "くず", "屑").any { name.contains(it) }) DISCARD else PUT_AWAY
    }
}

enum class ItemKind {
    /** 片付けが必要な物 */
    CLUTTER,

    /** 片付け先になる収納や置き場所（洗濯かご、ゴミ箱、本棚など）。ステップ3のプランで行き先に使う */
    STORAGE,
}

enum class Placement {
    /** 平面へのヒットテストで決めた */
    PLANE_HIT,

    /** 深度マップで物の表面に当てて決めた */
    DEPTH_HIT,

    /** 人が奥行きを手で直した */
    MANUAL,
    /** 平面が見つからず、決め打ちの距離に置いた */
    ESTIMATED,
}

/** 撮影した1枚と、そのときの頭の姿勢 */
data class Keyframe(
    val id: Int,
    val fileName: String,
    val timestampMs: Long,
    val headPosition: Vector3,
    /** 頭の向き（四元数 x, y, z, w） */
    val headRotation: List<Float>,
    val itemCount: Int = 0,
) {
    /** 撮ったときの頭の姿勢（ARCore の空間） */
    val headPose: Pose
        get() = Pose(
            headPosition,
            headRotation.takeIf { it.size == 4 }?.let { Quaternion(it[0], it[1], it[2], it[3]) } ?: Quaternion.Identity,
        )
}

data class PlaneSummary(
    val label: String,
    val center: Vector3,
    val widthM: Float,
    val depthM: Float,
)

/**
 * 奥行きを手で直す。Gemini の枠から決めた「見えている方向」は正確なことが多く、ずれるのは奥行きなので、
 * 撮影したときの頭の位置から物へ向かう線の上でだけ前後に動かす。
 * 2026-11-30 の実機スキャンで、暗い所や物が重なった所は深度が手前に出やすかったため。
 */
object DepthAdjust {
    /** provisional: ボタン1回で動かす距離（メートル） */
    const val STEP_M = 0.1f

    /** 頭にこれより近くはしない（メートル） */
    const val MIN_DISTANCE_M = 0.2f

    /** position を viewer から見た奥へ deltaM だけ動かす（負なら手前へ） */
    fun move(position: Vector3, viewer: Vector3, deltaM: Float): Vector3 {
        val offset = position - viewer
        val distance = offset.length
        if (distance < 1e-4f) return position
        val newDistance = maxOf(MIN_DISTANCE_M, distance + deltaM)
        return viewer + offset / distance * newDistance
    }
}

object RoomMapMerger {
    /**
     * 同じ物とみなす距離（メートル）。
     * provisional: 複数の方向から撮ると同じ物が少しずれた位置に出るため。実機の結果を見て調整する。
     */
    const val SAME_ITEM_RADIUS_M = 0.45f

    /**
     * 名前が違ってもカテゴリが同じならまとめる距離（メートル）。
     * provisional: 2026-11-30 の実機スキャンで、0.45m だと床の書類が8件1つにまとまってしまったので狭めた。
     */
    const val SAME_CATEGORY_RADIUS_M = 0.2f

    /**
     * 新しく見つけた物をマップに足す。近くに同じ名前かカテゴリの物があれば1つにまとめる。
     * まとめるときは平面ヒットの位置を優先し、どちらも同じ種類なら見つけた回数で重みをつけて平均する。
     * 返り値は新しい一覧と、追加または更新した項目。アンカーはここでは扱わない（位置が変わったら呼び出し側で作り直す）。
     */
    fun add(items: List<MappedItem>, found: MappedItem): Pair<List<MappedItem>, MappedItem> {
        val index = items.indexOfFirst { isSame(it, found) }
        if (index < 0) return (items + found) to found
        val old = items[index]
        val seen = old.seenCount + 1
        val keyframes = old.seenKeyframes + found.keyframeId
        val priority = minOf(old.priority, found.priority)
        val merged = when {
            // 手で直した位置は、あとから見つかった方で上書きしない
            old.placement == Placement.MANUAL ||
                (old.placement != Placement.ESTIMATED && found.placement == Placement.ESTIMATED) ->
                old.copy(seenCount = seen, priority = priority, seenKeyframes = keyframes)
            old.placement == Placement.ESTIMATED && found.placement != Placement.ESTIMATED ->
                found.copy(id = old.id, seenCount = seen, priority = priority, seenKeyframes = keyframes, decision = old.decision)
            else -> {
                val w = old.seenCount.toFloat()
                old.copy(
                    position = (old.position * w + found.position) / (w + 1f),
                    seenCount = seen,
                    priority = priority,
                    seenKeyframes = keyframes,
                )
            }
        }
        return items.toMutableList().also { it[index] = merged } to merged
    }

    /** 別の撮影画像で見つかった、同じ物らしいか */
    fun isSame(a: MappedItem, b: MappedItem): Boolean {
        if (b.keyframeId in a.seenKeyframes) return false
        if (a.kind != b.kind) return false
        val d = Vector3.distance(a.position, b.position)
        return (d <= SAME_ITEM_RADIUS_M && normalize(a.name) == normalize(b.name)) ||
            (d <= SAME_CATEGORY_RADIUS_M && a.category == b.category)
    }

    private fun normalize(s: String) = s.replace(Regex("[\\s　・]"), "").lowercase()
}
