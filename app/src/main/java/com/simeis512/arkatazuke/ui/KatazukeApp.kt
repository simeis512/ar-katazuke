package com.simeis512.arkatazuke.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.xr.compose.platform.LocalSession
import androidx.xr.compose.platform.LocalSpatialCapabilities
import androidx.xr.compose.spatial.Subspace
import androidx.xr.compose.subspace.SpatialPanel
import androidx.xr.compose.subspace.layout.SubspaceModifier
import androidx.xr.compose.subspace.layout.height
import androidx.xr.compose.subspace.layout.movable
import androidx.xr.compose.subspace.layout.resizable
import androidx.xr.compose.subspace.layout.width
import com.simeis512.arkatazuke.device.CameraCapture
import com.simeis512.arkatazuke.device.ArProbe
import com.simeis512.arkatazuke.device.CameraProbe
import com.simeis512.arkatazuke.gemini.ClutterAnalysis
import com.simeis512.arkatazuke.gemini.GeminiClient
import com.simeis512.arkatazuke.plan.CleanupGuide
import com.simeis512.arkatazuke.scan.RoomScanner
import com.simeis512.arkatazuke.settings.SettingsStore
import kotlinx.coroutines.launch

/**
 * アプリの画面。XR 環境では空間パネル1枚に、通常の Android では全画面に表示する。
 * 上のタブで「部屋スキャン」（ステップ2）、「片付けプラン」（ステップ3）、「接続テスト」（ステップ1と実機確認）を切り替える。
 */
@Composable
fun KatazukeApp() {
    // スキャナーは画面の作り（ホーム空間の 2D / フル空間の SpatialPanel）より外で持つ。
    // フル空間に切り替えると下の分岐が入れ替わり、中で作ると作り直されてラベルが消えるため。
    val context = LocalContext.current
    val session = LocalSession.current
    val scanner = remember(session) {
        session?.let { s ->
            val store = SettingsStore(context)
            RoomScanner(context, s) { GeminiClient(store.apiKey, store.model) }
        }
    }
    val guide = remember(scanner) {
        if (session == null || scanner == null) null else {
            val store = SettingsStore(context)
            CleanupGuide(context, session, scanner) { GeminiClient(store.apiKey, store.model) }
        }
    }
    DisposableEffect(scanner, guide) {
        onDispose {
            guide?.close()
            scanner?.close()
        }
    }
    // タブもここで持つ。フル空間に切り替えると画面の作りが入れ替わり、中で持つと最初のタブに戻ってしまうため
    var tab by rememberSaveable { mutableIntStateOf(0) }
    CompositionLocalProvider(LocalRoomScanner provides scanner, LocalCleanupGuide provides guide) {
        AppLayout(tab) { tab = it }
    }
}

@Composable
private fun AppLayout(tab: Int, onTab: (Int) -> Unit) {
    if (LocalSpatialCapabilities.current.isSpatialUiEnabled) {
        Subspace {
            SpatialPanel(
                SubspaceModifier.width(900.dp).height(1100.dp).movable().resizable()
            ) {
                Surface { TabbedScreens(tab, onTab, Modifier.fillMaxSize().padding(24.dp)) }
            }
        }
    } else {
        Surface { TabbedScreens(tab, onTab, Modifier.fillMaxSize().systemBarsPadding().padding(16.dp)) }
    }
}

@Composable
private fun TabbedScreens(tab: Int, onTab: (Int) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PrimaryTabRow(selectedTabIndex = tab) {
            listOf("部屋スキャン", "片付けプラン", "接続テスト").forEachIndexed { i, title ->
                Tab(selected = tab == i, onClick = { onTab(i) }, text = { Text(title) })
            }
        }
        when (tab) {
            0 -> ScanScreen(Modifier.fillMaxSize())
            1 -> PlanScreen(Modifier.fillMaxSize())
            else -> MainScreen(Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun MainScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val store = remember { SettingsStore(context) }
    val scope = rememberCoroutineScope()

    var apiKey by remember { mutableStateOf(store.apiKey) }
    var model by remember { mutableStateOf(store.model) }
    var image by remember { mutableStateOf<Bitmap?>(null) }
    var loading by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<ClutterAnalysis?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var cameraInfo by remember { mutableStateOf<String?>(null) }
    var captureInfo by remember { mutableStateOf<String?>(null) }
    var arInfo by remember { mutableStateOf<String?>(null) }
    val session = LocalSession.current

    fun runArProbe() {
        val s = session ?: run { arInfo = "XR セッションがありません（XR 端末ではない？）"; return }
        arInfo = "確認中…（約10秒、部屋を見回してください）"
        scope.launch {
            arInfo = runCatching { ArProbe.run(context, s) }
                .getOrElse { "失敗: ${it.javaClass.simpleName}: ${it.message}" }
        }
    }
    val requestArPermissions = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { runArProbe() }

    fun captureWithCamera2() {
        captureInfo = "撮影中…"
        scope.launch {
            captureInfo = runCatching { CameraCapture.captureOne(context) }
                .fold(
                    onSuccess = {
                        image = ImageUtil.scaleDown(it.bitmap)
                        result = null
                        error = null
                        it.report
                    },
                    onFailure = { "失敗: ${it.javaClass.simpleName}: ${it.message}" },
                )
        }
    }
    val requestCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) captureWithCamera2() else captureInfo = "カメラの権限がありません"
    }

    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            image = ImageUtil.loadScaled(context, uri)
            result = null
            error = null
        }
    }
    val takePicture = rememberLauncherForActivityResult(ActivityResultContracts.TakePicturePreview()) { bmp ->
        if (bmp != null) {
            image = ImageUtil.scaleDown(bmp)
            result = null
            error = null
        }
    }

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Gemini 接続テスト", style = MaterialTheme.typography.headlineSmall)

        // --- 設定 ---
        OutlinedTextField(
            value = apiKey,
            onValueChange = { apiKey = it },
            label = { Text("Gemini APIキー") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = model,
            onValueChange = { model = it },
            label = { Text("モデル名") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = {
            store.apiKey = apiKey
            store.model = model
            model = store.model
        }) { Text("設定を保存") }

        HorizontalDivider()

        // --- 画像の取得 ---
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }) { Text("写真を選ぶ") }
            OutlinedButton(onClick = {
                runCatching { takePicture.launch(null) }
                    .onFailure { error = "カメラアプリを起動できませんでした: ${it.message}" }
            }) { Text("撮影する") }
        }
        image?.let {
            Image(
                bitmap = it.asImageBitmap(),
                contentDescription = "解析する写真",
                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
            )
        }

        Button(
            enabled = image != null && !loading,
            onClick = {
                val bmp = image ?: return@Button
                store.apiKey = apiKey
                store.model = model
                loading = true
                error = null
                result = null
                scope.launch {
                    try {
                        result = GeminiClient(store.apiKey, store.model)
                            .analyzeClutter(ImageUtil.toJpeg(bmp))
                    } catch (e: Exception) {
                        error = e.message ?: e.toString()
                    } finally {
                        loading = false
                    }
                }
            },
        ) { Text("Gemini で片付け対象を探す") }

        if (loading) CircularProgressIndicator()
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        result?.let { AnalysisView(it) }

        HorizontalDivider()

        // --- 実機確認 ---
        Text("実機の確認", style = MaterialTheme.typography.titleMedium)
        OutlinedButton(onClick = { cameraInfo = CameraProbe.describe(context) }) {
            Text("カメラ一覧を調べる")
        }
        cameraInfo?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        OutlinedButton(onClick = {
            if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                captureWithCamera2()
            } else {
                requestCamera.launch(Manifest.permission.CAMERA)
            }
        }) { Text("アプリから直接撮る（Camera2）") }
        captureInfo?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        OutlinedButton(onClick = {
            val missing = AR_PERMISSIONS.filter {
                context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isEmpty()) runArProbe() else requestArPermissions.launch(missing.toTypedArray())
        }) { Text("ARCore の機能を確かめる") }
        arInfo?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun AnalysisView(analysis: ClutterAnalysis) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(analysis.summary, style = MaterialTheme.typography.bodyLarge)
        if (analysis.items.isEmpty()) Text("片付け対象は見つかりませんでした")
        analysis.items.forEach { item ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(
                        "優先度${item.priority}  ${item.name}（${item.category}）",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text("場所: ${item.whereInImage}", style = MaterialTheme.typography.bodySmall)
                    Text("どうする: ${item.suggestedAction}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
