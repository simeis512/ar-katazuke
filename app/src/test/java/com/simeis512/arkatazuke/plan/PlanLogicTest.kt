package com.simeis512.arkatazuke.plan

import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import com.simeis512.arkatazuke.gemini.DraftTask
import com.simeis512.arkatazuke.gemini.PlanDraft
import com.simeis512.arkatazuke.scan.Decision
import com.simeis512.arkatazuke.scan.ItemKind
import com.simeis512.arkatazuke.scan.MappedItem
import com.simeis512.arkatazuke.scan.Placement
import com.simeis512.arkatazuke.scan.RoomMap
import com.simeis512.arkatazuke.scan.RoomMapMerger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlanLogicTest {
    private fun item(id: String, name: String, kind: ItemKind = ItemKind.CLUTTER, priority: Int = 2, pos: Vector3 = Vector3(0f, 0f, -1f)) =
        MappedItem(
            id = id, name = name, category = "衣類", suggestedAction = "しまう", priority = priority,
            position = pos, placement = Placement.PLANE_HIT, surface = "FLOOR", keyframeId = 0,
            box2d = listOf(0, 0, 10, 10), kind = kind,
        )

    private val map = RoomMap(
        items = listOf(
            item("uuid-shirt", "シャツ"),
            item("uuid-can", "空き缶", priority = 1),
            item("uuid-basket", "洗濯かご", ItemKind.STORAGE),
            item("uuid-book", "本", priority = 3),
        )
    )

    private fun task(vararg ids: String, dest: String = "") = DraftTask(ids.toList(), dest, "", "", "", 3)

    @Test
    fun prompt_usesShortIdsPerKind() {
        val prompt = PlanPrompt.build(map)
        assertEquals(
            mapOf("i1" to "uuid-shirt", "i2" to "uuid-can", "i3" to "uuid-book", "s1" to "uuid-basket"),
            prompt.ids,
        )
        assertTrue(prompt.text.contains("i2: 空き缶（衣類）【しまう】優先度1"))
        assertTrue(prompt.text.contains("s1: 洗濯かご【しまう所】"))
        assertFalse("長い ID は渡さない", prompt.text.contains("uuid-"))
    }

    @Test
    fun builder_mapsIdsAndKeepsOrder() {
        val prompt = PlanPrompt.build(map)
        val plan = PlanBuilder.build(PlanDraft("", listOf(task("i2"), task("i1", "i3", dest = "s1"))), prompt.ids, map)
        assertEquals(listOf(listOf("uuid-can"), listOf("uuid-shirt", "uuid-book")), plan.tasks.map { it.itemIds })
        assertNull(plan.tasks[0].destinationId)
        assertEquals("uuid-basket", plan.tasks[1].destinationId)
        assertEquals("行き先が空なら置き場所の名前", "洗濯かご", plan.tasks[1].destination)
    }

    @Test
    fun builder_dropsUnknownDuplicateAndBadDestination() {
        val prompt = PlanPrompt.build(map)
        val draft = PlanDraft(
            "",
            listOf(
                task("i9", "s1"), // 知らない物と、置き場所を物として指定 → 空なので捨てる
                task("i1", dest = "i2"), // 物を行き先にはしない
                task("i1", "i2"), // シャツは2回目なので空き缶だけ
            ),
        )
        val plan = PlanBuilder.build(draft, prompt.ids, map)
        assertEquals(listOf(listOf("uuid-shirt"), listOf("uuid-can"), listOf("uuid-book")), plan.tasks.map { it.itemIds })
        assertNull(plan.tasks[0].destinationId)
    }

    @Test
    fun builder_appendsLeftoverItemsByPriority() {
        val prompt = PlanPrompt.build(map)
        val plan = PlanBuilder.build(PlanDraft("", emptyList()), prompt.ids, map)
        assertEquals(listOf("uuid-can", "uuid-shirt", "uuid-book"), plan.tasks.map { it.itemIds.single() })
        assertEquals("シャツ", plan.tasks[1].title)
    }

    @Test
    fun plan_tracksProgress() {
        val prompt = PlanPrompt.build(map)
        var plan = PlanBuilder.build(PlanDraft("", emptyList()), prompt.ids, map)
        assertEquals(0, plan.nextIndex)
        plan = plan.withDone(0, true)
        assertEquals(1, plan.nextIndex)
        assertEquals(1, plan.doneCount)
        plan = plan.withDone(1, true).withDone(2, true)
        assertNull(plan.nextIndex)
    }

    @Test
    fun merger_keepsStorageApartFromClutter() {
        val a = item("a", "かご", ItemKind.STORAGE)
        val b = item("b", "かご").copy(keyframeId = 1, seenKeyframes = listOf(1))
        assertFalse(RoomMapMerger.isSame(a, b))
    }

    @Test
    fun arrow_hiddenWhenTargetIsInView() {
        val head = Pose(Vector3(0f, 1.5f, 0f), Quaternion.Identity)
        assertNull(GuideMath.arrowAngleDeg(head, Vector3(0.1f, 1.5f, -2f)))
    }

    @Test
    fun arrow_pointsTowardTarget() {
        val head = Pose(Vector3(0f, 1.5f, 0f), Quaternion.Identity)
        assertEquals(0f, GuideMath.arrowAngleDeg(head, Vector3(2f, 1.5f, -1f))!!, 0.5f) // 右
        assertEquals(180f, kotlin.math.abs(GuideMath.arrowAngleDeg(head, Vector3(-2f, 1.5f, -1f))!!), 0.5f) // 左
        assertEquals(-90f, GuideMath.arrowAngleDeg(head, Vector3(0f, 0f, -0.5f))!!, 0.5f) // 足もと
    }

    @Test
    fun arrow_followsHeadRotation() {
        // 右（-y 軸まわり）に 90 度向いた頭から見ると、正面（-z）の物は左にある
        val head = Pose(Vector3(0f, 1.5f, 0f), Quaternion.fromAxisAngle(Vector3.Up, -90f))
        val angle = GuideMath.arrowAngleDeg(head, Vector3(0f, 1.5f, -2f))
        assertNotNull(angle)
        assertEquals(180f, kotlin.math.abs(angle!!), 0.5f)
    }

    @Test
    fun skippedItemsStayOutOfThePlan() {
        val m = map.copy(items = map.items.map {
            when (it.id) {
                "uuid-book" -> it.copy(decision = Decision.SKIP)
                "uuid-can" -> it.copy(decision = Decision.DISCARD)
                else -> it
            }
        })
        val prompt = PlanPrompt.build(m)
        assertFalse(prompt.text.contains("本"))
        assertTrue(prompt.text.contains("空き缶（衣類）【捨てる】"))
        // Gemini が対象外の物を入れてきても捨てる。残りにも入れない
        val plan = PlanBuilder.build(PlanDraft("", listOf(task("i1", "i3"))), prompt.ids + ("i3" to "uuid-book"), m)
        assertEquals(listOf(listOf("uuid-shirt"), listOf("uuid-can")), plan.tasks.map { it.itemIds })
    }

    @Test
    fun placeNamesGuessTrash() {
        assertEquals(Decision.DISCARD, Decision.guessForPlace("ゴミ箱"))
        assertEquals(Decision.PUT_AWAY, Decision.guessForPlace("本棚"))
    }
}
