package com.simeis512.arkatazuke.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.simeis512.arkatazuke.scan.Placement
import com.simeis512.arkatazuke.scan.RoomScanner
import com.simeis512.arkatazuke.settings.SettingsStore

/** アプリ全体で1つの部屋スキャナー（XR 端末でないときは null） */
internal val LocalRoomScanner = staticCompositionLocalOf<RoomScanner?> { null }

/** 平面検出・頭の位置・カメラに要る権限 */
internal val AR_PERMISSIONS = listOf(
    "android.permission.SCENE_UNDERSTANDING_COARSE",
    "android.permission.HEAD_TRACKING",
    "android.permission.SCENE_UNDERSTANDING_FINE",
    Manifest.permission.CAMERA,
)

/**
 * ステップ2: 部屋スキャンの画面。見回すと自動で撮影し、見つけた物を一覧と AR ラベルで見せる。
 */
@Composable
fun ScanScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scanner = LocalRoomScanner.current
    if (scanner == null) {
        Text("部屋スキャンは XR 端末（XREAL AURA など）でだけ使えます", modifier)
        return
    }
    val store = remember { SettingsStore(context) }
    val state by scanner.state.collectAsState()

    // 権限ダイアログのあとに実行する操作
    val pending = remember { arrayOfNulls<() -> Unit>(1) }
    val requestPermissions = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted -> if (granted.values.all { it }) pending[0]?.invoke() }
    fun withPermissions(action: () -> Unit) {
        val missing = AR_PERMISSIONS.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) action() else {
            pending[0] = action
            requestPermissions.launch(missing.toTypedArray())
        }
    }

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("部屋スキャン", style = MaterialTheme.typography.headlineSmall)
        Text(
            "「スキャン開始」を押したら、部屋をゆっくり見回してください。頭を止めると自動で撮影し、" +
                "Gemini が片付けの必要な物を探して、その場所にラベルを出します。",
            style = MaterialTheme.typography.bodyMedium,
        )
        if (store.apiKey.isBlank()) {
            Text("先に「接続テスト」タブで Gemini APIキーを保存してください", color = MaterialTheme.colorScheme.error)
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            when (state.phase) {
                RoomScanner.Phase.IDLE -> {
                    Button(onClick = { withPermissions { scanner.start() } }) { Text("スキャン開始") }
                    OutlinedButton(onClick = { withPermissions { scanner.loadPrevious() } }) { Text("前回のマップを表示") }
                    OutlinedButton(onClick = { scanner.exitFullSpace() }) { Text("ホーム空間に戻す") }
                }
                RoomScanner.Phase.MAPPING -> {
                    Button(onClick = { scanner.startCapturing() }) { Text("撮影を始める") }
                    OutlinedButton(onClick = { scanner.stop() }) { Text("終了して保存") }
                }
                RoomScanner.Phase.CAPTURING -> {
                    Button(onClick = { scanner.stop() }) { Text("終了して保存") }
                    OutlinedButton(onClick = { scanner.captureNow() }) { Text("今の方向を撮る") }
                }
            }
            Checkbox(checked = state.showPlanes, onCheckedChange = { scanner.setShowPlanes(it) })
            Text("平面を表示")
        }
        if (state.phase == RoomScanner.Phase.MAPPING) {
            Text(
                if (state.floorFound) "床が見つかりました。床・机・壁に色の板が出ていない所を見回してから「撮影を始める」を押してください"
                else "まだ床が見つかっていません。足元や床の広い所を見てください",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        state.depthPreview?.let {
            Text("深度（左目、近い=赤 / 遠い=青）", style = MaterialTheme.typography.titleSmall)
            Image(
                bitmap = it.asImageBitmap(),
                contentDescription = "深度マップ",
                modifier = Modifier.size(240.dp),
            )
        }

        Text(
            buildString {
                append(if (state.trackingOk) "追跡中" else "追跡待ち")
                append(" ・ 平面 ${state.planes} 枚 ・ 撮影 ${state.keyframes} 枚")
                if (state.analyzing > 0) append(" ・ 解析中 ${state.analyzing} 枚")
                append(" ・ 見つけた物 ${state.map.items.size} 件")
                if (state.saved) append(" ・ 保存済み")
            },
            style = MaterialTheme.typography.titleSmall,
        )

        state.map.items.sortedBy { it.priority }.forEach { item ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("優先度${item.priority}  ${item.name}（${item.category}）", style = MaterialTheme.typography.titleSmall)
                    Text("どうする: ${item.suggestedAction}", style = MaterialTheme.typography.bodySmall)
                    val p = item.position
                    Text(
                        "位置 (%.2f, %.2f, %.2f) m ・ %s ・ %d 枚で検出%s".format(
                            p.x, p.y, p.z,
                            when (item.placement) {
                                Placement.PLANE_HIT -> "面: ${item.surface}"
                                Placement.DEPTH_HIT -> "深度"
                                Placement.ESTIMATED -> "推定"
                            },
                            item.seenCount,
                            if (item.anchorUuid != null) " ・ アンカー保存済み" else "",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        if (state.log.isNotEmpty()) {
            HorizontalDivider()
            Text("ログ", style = MaterialTheme.typography.titleSmall)
            state.log.asReversed().forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
