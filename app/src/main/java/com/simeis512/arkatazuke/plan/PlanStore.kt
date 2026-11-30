package com.simeis512.arkatazuke.plan

import com.simeis512.arkatazuke.scan.RoomMapStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 片付けプランを部屋マップと同じフォルダに plan.json として保存する。
 * 新しいスキャンを始めるとフォルダごと消える（マップが変わればプランも作り直す）。
 */
class PlanStore(mapStore: RoomMapStore) {
    private val file = File(mapStore.dir, "plan.json")

    fun save(plan: CleanupPlan) {
        file.writeText(toJson(plan).toString(2))
    }

    fun load(): CleanupPlan? = file.takeIf { it.exists() }?.let { runCatching { fromJson(JSONObject(it.readText())) }.getOrNull() }

    fun delete() {
        file.delete()
    }

    companion object {
        const val VERSION = 1

        fun toJson(plan: CleanupPlan): JSONObject = JSONObject()
            .put("version", VERSION)
            .put("summary", plan.summary)
            .put("preparation", JSONArray().apply {
                plan.preparation.forEach { put(JSONObject().put("name", it.name).put("note", it.note).put("done", it.done)) }
            })
            .put("tasks", JSONArray().apply {
                plan.tasks.forEach { t ->
                    put(
                        JSONObject()
                            .put("item_ids", JSONArray(t.itemIds))
                            .put("destination_id", t.destinationId ?: JSONObject.NULL)
                            .put("destination", t.destination)
                            .put("title", t.title)
                            .put("instruction", t.instruction)
                            .put("minutes", t.minutes)
                            .put("done", t.done)
                    )
                }
            })

        fun fromJson(o: JSONObject): CleanupPlan {
            val arr = o.optJSONArray("tasks") ?: JSONArray()
            val tasks = List(arr.length()) { i ->
                val t = arr.getJSONObject(i)
                val ids = t.optJSONArray("item_ids") ?: JSONArray()
                PlanTask(
                    itemIds = List(ids.length()) { ids.getString(it) },
                    destinationId = if (t.isNull("destination_id")) null else t.optString("destination_id"),
                    destination = t.optString("destination"),
                    title = t.optString("title"),
                    instruction = t.optString("instruction"),
                    minutes = t.optInt("minutes", 1),
                    done = t.optBoolean("done"),
                )
            }
            val prep = o.optJSONArray("preparation") ?: JSONArray()
            val preparation = List(prep.length()) { i ->
                val p = prep.getJSONObject(i)
                PrepItem(p.optString("name"), p.optString("note"), p.optBoolean("done"))
            }
            return CleanupPlan(o.optString("summary"), tasks, preparation)
        }
    }
}
