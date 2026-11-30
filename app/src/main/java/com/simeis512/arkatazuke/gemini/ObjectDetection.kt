package com.simeis512.arkatazuke.gemini

import org.json.JSONObject

/** 撮影画像1枚から見つけた、片付けが必要な物（画像内の枠つき） */
data class DetectedItem(
    val name: String,
    val category: String,
    val suggestedAction: String,
    /** 1 = すぐ, 2 = 普通, 3 = 後回し */
    val priority: Int,
    /** [ymin, xmin, ymax, xmax]、0〜1000 に正規化（Gemini の物体検出の慣習） */
    val box2d: List<Int>,
)

internal object DetectionSchema {
    val prompt = """
        あなたは部屋の片付けアドバイザーです。
        この写真に写っている、片付けが必要な物（床や机に置きっぱなしの物、出しっぱなしの物、ゴミなど）を検出してください。
        元の場所にきちんと収まっている物や、家具・家電そのものは含めないでください。
        鏡・窓ガラス・画面に映り込んだ物は実物ではないので含めないでください。
        同じ種類の物がまとまって置かれているときは1つの項目にまとめてください（例: 床の上の服の山）。
        box_2d は物を囲む枠で、[ymin, xmin, ymax, xmax] を画像の幅と高さに対して 0〜1000 に正規化した整数で答えてください。
        名前と片付け方は短い日本語で答えてください。
    """.trimIndent()

    val responseSchema: JSONObject = JSONObject(
        """
        {
          "type": "OBJECT",
          "properties": {
            "items": {
              "type": "ARRAY",
              "items": {
                "type": "OBJECT",
                "properties": {
                  "name": { "type": "STRING", "description": "物の名前" },
                  "category": { "type": "STRING", "description": "衣類、書類、食器、ゴミ、本、小物 など" },
                  "suggested_action": { "type": "STRING", "description": "どう片付けるか" },
                  "priority": { "type": "INTEGER", "description": "1=すぐ, 2=普通, 3=後回し" },
                  "box_2d": { "type": "ARRAY", "items": { "type": "INTEGER" }, "description": "[ymin, xmin, ymax, xmax] 0〜1000" }
                },
                "required": ["name", "category", "suggested_action", "priority", "box_2d"]
              }
            }
          },
          "required": ["items"]
        }
        """.trimIndent()
    )

    fun parse(json: String): List<DetectedItem> {
        val arr = JSONObject(json).optJSONArray("items") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val b = o.optJSONArray("box_2d") ?: continue
                if (b.length() != 4) continue
                val box = List(4) { b.optInt(it).coerceIn(0, 1000) }
                if (box[2] <= box[0] || box[3] <= box[1]) continue
                add(
                    DetectedItem(
                        name = o.optString("name"),
                        category = o.optString("category"),
                        suggestedAction = o.optString("suggested_action"),
                        priority = o.optInt("priority", 2).coerceIn(1, 3),
                        box2d = box,
                    )
                )
            }
        }
    }
}
