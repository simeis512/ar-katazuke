package com.simeis512.arkatazuke.gemini

import org.json.JSONObject

/** Gemini が返した片付けプランそのまま（ID は短い ID のまま。確かめるのは plan/PlanBuilder） */
data class PlanDraft(
    val summary: String,
    val tasks: List<DraftTask>,
)

data class DraftTask(
    /** 片付ける物の短い ID（i1, i2 …） */
    val itemIds: List<String>,
    /** 行き先の置き場所の短い ID（s1 …）。合う置き場所がなければ空 */
    val destinationId: String,
    /** 行き先を言葉で（置き場所がマップにないときに使う） */
    val destination: String,
    val title: String,
    val instruction: String,
    val minutes: Int,
)

internal object PlanSchema {
    val responseSchema: JSONObject = JSONObject(
        """
        {
          "type": "OBJECT",
          "properties": {
            "summary": { "type": "STRING", "description": "プラン全体の一言（何分くらいで、どこから片付けるか）" },
            "tasks": {
              "type": "ARRAY",
              "items": {
                "type": "OBJECT",
                "properties": {
                  "item_ids": { "type": "ARRAY", "items": { "type": "STRING" }, "description": "片付ける物の ID（i で始まる）" },
                  "destination_id": { "type": "STRING", "description": "行き先の置き場所の ID（s で始まる）。なければ空文字" },
                  "destination": { "type": "STRING", "description": "行き先を言葉で" },
                  "title": { "type": "STRING", "description": "15文字以内の短い指示" },
                  "instruction": { "type": "STRING", "description": "1〜2文の説明" },
                  "minutes": { "type": "INTEGER", "description": "おおよその所要時間（分）" }
                },
                "required": ["item_ids", "destination_id", "destination", "title", "instruction", "minutes"]
              }
            }
          },
          "required": ["summary", "tasks"]
        }
        """.trimIndent()
    )

    fun parse(json: String): PlanDraft {
        val root = JSONObject(json)
        val arr = root.optJSONArray("tasks")
        val tasks = if (arr == null) emptyList() else List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            val ids = o.optJSONArray("item_ids")
            DraftTask(
                itemIds = if (ids == null) emptyList() else List(ids.length()) { ids.optString(it) },
                destinationId = o.optString("destination_id"),
                destination = o.optString("destination"),
                title = o.optString("title"),
                instruction = o.optString("instruction"),
                minutes = o.optInt("minutes", 1),
            )
        }
        return PlanDraft(root.optString("summary"), tasks)
    }
}
