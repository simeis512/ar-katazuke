package com.simeis512.arkatazuke.scan

import android.content.Context
import androidx.xr.runtime.math.Pose
import androidx.xr.runtime.math.Quaternion
import androidx.xr.runtime.math.Vector3
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 部屋マップを JSON で端末に保存する。撮影画像（JPEG）も同じフォルダに置く。
 * 保存先: アプリ専用領域の scan/（他のアプリからは見えない）
 */
class RoomMapStore(context: Context) {
    val dir: File = File(context.filesDir, "scan").apply { mkdirs() }
    private val mapFile = File(dir, "room_map.json")

    fun keyframeFile(id: Int): File = File(dir, "keyframe_$id.jpg")

    /**
     * 深度マップを保存する（調査用）。keyframe_<id>_depth.f32 は float32 リトルエンディアンの行優先、
     * keyframe_<id>_depth.json に大きさと視点の姿勢・視野角を書く。
     */
    fun saveDepth(id: Int, d: DepthSnapshot) {
        val bytes = java.nio.ByteBuffer.allocate(d.depth.size * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bytes.asFloatBuffer().put(d.depth)
        File(dir, "keyframe_${id}_depth.f32").writeBytes(bytes.array())
        val p = d.viewPose
        File(dir, "keyframe_${id}_depth.json").writeText(
            JSONObject()
                .put("width", d.width)
                .put("height", d.height)
                .put("view_position", vec(p.translation))
                .put("view_rotation", JSONArray(listOf(p.rotation.x, p.rotation.y, p.rotation.z, p.rotation.w).map { it.toDouble() }))
                .put("angle_left", d.angleLeft.toDouble())
                .put("angle_right", d.angleRight.toDouble())
                .put("angle_up", d.angleUp.toDouble())
                .put("angle_down", d.angleDown.toDouble())
                .toString(2)
        )
    }

    /** スキャンのログ（adb で読む用） */
    val logFile: File get() = File(dir, "scan_log.txt")

    fun save(map: RoomMap) {
        mapFile.writeText(toJson(map).toString(2))
    }

    fun load(): RoomMap? = mapFile.takeIf { it.exists() }?.let { fromJson(JSONObject(it.readText())) }

    /** 前回の撮影画像とマップを消す（新しいスキャンを始めるとき） */
    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }

    companion object {
        /** 2: 物ごとに kind（CLUTTER / STORAGE）を足した。3: decision を足した。1 と 2 も読める */
        const val VERSION = 3

        fun toJson(map: RoomMap): JSONObject = JSONObject()
            .put("version", VERSION)
            .put("items", JSONArray().apply {
                map.items.forEach { i ->
                    put(
                        JSONObject()
                            .put("id", i.id)
                            .put("name", i.name)
                            .put("category", i.category)
                            .put("suggested_action", i.suggestedAction)
                            .put("priority", i.priority)
                            .put("position", vec(i.position))
                            .put("placement", i.placement.name)
                            .put("surface", i.surface)
                            .put("anchor_uuid", i.anchorUuid ?: JSONObject.NULL)
                            .put("anchor_local_pose", i.anchorLocalPose?.let { pose(it) } ?: JSONObject.NULL)
                            .put("keyframe_id", i.keyframeId)
                            .put("box_2d", JSONArray(i.box2d))
                            .put("seen_count", i.seenCount)
                            .put("seen_keyframes", JSONArray(i.seenKeyframes))
                            .put("kind", i.kind.name)
                            .put("decision", i.decision.name)
                    )
                }
            })
            .put("keyframes", JSONArray().apply {
                map.keyframes.forEach { k ->
                    put(
                        JSONObject()
                            .put("id", k.id)
                            .put("file", k.fileName)
                            .put("timestamp_ms", k.timestampMs)
                            .put("head_position", vec(k.headPosition))
                            .put("head_rotation", JSONArray(k.headRotation.map { it.toDouble() }))
                            .put("item_count", k.itemCount)
                    )
                }
            })
            .put("planes", JSONArray().apply {
                map.planes.forEach { p ->
                    put(
                        JSONObject()
                            .put("label", p.label)
                            .put("center", vec(p.center))
                            .put("width_m", p.widthM.toDouble())
                            .put("depth_m", p.depthM.toDouble())
                    )
                }
            })

        fun fromJson(o: JSONObject): RoomMap {
            val items = o.optJSONArray("items").objects().map { i ->
                MappedItem(
                    id = i.getString("id"),
                    name = i.optString("name"),
                    category = i.optString("category"),
                    suggestedAction = i.optString("suggested_action"),
                    priority = i.optInt("priority", 2),
                    position = vec(i.getJSONArray("position")),
                    placement = runCatching { Placement.valueOf(i.optString("placement")) }.getOrDefault(Placement.ESTIMATED),
                    surface = i.optString("surface"),
                    anchorUuid = if (i.isNull("anchor_uuid")) null else i.optString("anchor_uuid"),
                    anchorLocalPose = i.optJSONArray("anchor_local_pose")?.let { pose(it) },
                    keyframeId = i.optInt("keyframe_id"),
                    box2d = i.optJSONArray("box_2d")?.let { b -> List(b.length()) { b.getInt(it) } } ?: emptyList(),
                    seenCount = i.optInt("seen_count", 1),
                    seenKeyframes = i.optJSONArray("seen_keyframes")?.let { a -> List(a.length()) { a.getInt(it) } }
                        ?: listOf(i.optInt("keyframe_id")),
                    // version 1 には kind がない（すべて片付ける物）
                    kind = runCatching { ItemKind.valueOf(i.optString("kind")) }.getOrDefault(ItemKind.CLUTTER),
                ).let { item ->
                    // decision がなければ、置き場所は名前から推し、物は「しまう」にする
                    val decision = runCatching { Decision.valueOf(i.optString("decision")) }.getOrNull()
                        ?: if (item.kind == ItemKind.STORAGE) Decision.guessForPlace(item.name) else Decision.PUT_AWAY
                    item.copy(decision = decision)
                }
            }
            val keyframes = o.optJSONArray("keyframes").objects().map { k ->
                Keyframe(
                    id = k.getInt("id"),
                    fileName = k.optString("file"),
                    timestampMs = k.optLong("timestamp_ms"),
                    headPosition = vec(k.getJSONArray("head_position")),
                    headRotation = k.getJSONArray("head_rotation").let { r -> List(r.length()) { r.getDouble(it).toFloat() } },
                    itemCount = k.optInt("item_count"),
                )
            }
            val planes = o.optJSONArray("planes").objects().map { p ->
                PlaneSummary(
                    label = p.optString("label"),
                    center = vec(p.getJSONArray("center")),
                    widthM = p.optDouble("width_m").toFloat(),
                    depthM = p.optDouble("depth_m").toFloat(),
                )
            }
            return RoomMap(items, keyframes, planes)
        }

        /** [x, y, z, qx, qy, qz, qw] */
        private fun pose(p: Pose) = JSONArray(
            listOf(p.translation.x, p.translation.y, p.translation.z, p.rotation.x, p.rotation.y, p.rotation.z, p.rotation.w)
                .map { it.toDouble() }
        )
        private fun pose(a: JSONArray): Pose? {
            if (a.length() != 7) return null
            val f = List(7) { a.getDouble(it).toFloat() }
            return Pose(Vector3(f[0], f[1], f[2]), Quaternion(f[3], f[4], f[5], f[6]))
        }

        internal fun vec(v: Vector3) = JSONArray().put(v.x.toDouble()).put(v.y.toDouble()).put(v.z.toDouble())
        private fun vec(a: JSONArray) = Vector3(a.getDouble(0).toFloat(), a.getDouble(1).toFloat(), a.getDouble(2).toFloat())
        private fun JSONArray?.objects(): List<JSONObject> =
            if (this == null) emptyList() else List(length()) { getJSONObject(it) }
    }
}
