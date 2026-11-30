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
    /** 片付け先になる収納や置き場所なら true（ステップ3のプランで行き先に使う） */
    val isStorage: Boolean = false,
    /** 物なら捨てる物か、置き場所なら捨てる所（ゴミ箱など）か。仮の判断で、あとで人が直す */
    val discard: Boolean = false,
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
        また、物の片付け先になる収納や置き場所（洗濯かご、ゴミ箱、本棚、棚、引き出し、クローゼット、書類トレー、机の上など）が
        写っていれば、storage に名前と枠を挙げてください。家具そのものでも、片付け先になるなら storage に入れてかまいません。
        物の decision は、ゴミ・空き箱・不要そうな物なら「捨てる」、それ以外は「しまう」にしてください（あとで人が直します）。
        storage の role は、ゴミ箱やゴミ袋なら「捨てる」、それ以外は「しまう」にしてください。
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
                  "box_2d": { "type": "ARRAY", "items": { "type": "INTEGER" }, "description": "[ymin, xmin, ymax, xmax] 0〜1000" },
                  "decision": { "type": "STRING", "enum": ["しまう", "捨てる"], "description": "しまう物か捨てる物か（仮の判断）" }
                },
                "required": ["name", "category", "suggested_action", "priority", "box_2d", "decision"]
              }
            },
            "storage": {
              "type": "ARRAY",
              "description": "片付け先になる収納や置き場所",
              "items": {
                "type": "OBJECT",
                "properties": {
                  "name": { "type": "STRING", "description": "収納や置き場所の名前（例: 洗濯かご、本棚）" },
                  "box_2d": { "type": "ARRAY", "items": { "type": "INTEGER" }, "description": "[ymin, xmin, ymax, xmax] 0〜1000" },
                  "role": { "type": "STRING", "enum": ["しまう", "捨てる"], "description": "物をしまう所か、捨てる所（ゴミ箱・ゴミ袋）か" }
                },
                "required": ["name", "box_2d"]
              }
            }
          },
          "required": ["items"]
        }
        """.trimIndent()
    )

    fun parse(json: String): List<DetectedItem> {
        val root = JSONObject(json)
        return buildList {
            root.optJSONArray("items")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val box = box(o) ?: continue
                    add(
                        DetectedItem(
                            name = o.optString("name"),
                            category = o.optString("category"),
                            suggestedAction = o.optString("suggested_action"),
                            priority = o.optInt("priority", 2).coerceIn(1, 3),
                            box2d = box,
                            discard = o.optString("decision") == "捨てる",
                        )
                    )
                }
            }
            root.optJSONArray("storage")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val box = box(o) ?: continue
                    add(
                        DetectedItem(
                            name = o.optString("name"),
                            category = STORAGE_CATEGORY,
                            suggestedAction = "",
                            priority = 3,
                            box2d = box,
                            isStorage = true,
                            discard = o.optString("role") == "捨てる",
                        )
                    )
                }
            }
        }
    }

    const val STORAGE_CATEGORY = "置き場所"

    private fun box(o: JSONObject): List<Int>? {
        val b = o.optJSONArray("box_2d") ?: return null
        if (b.length() != 4) return null
        val box = List(4) { b.optInt(it).coerceIn(0, 1000) }
        if (box[2] <= box[0] || box[3] <= box[1]) return null
        return box
    }
}
