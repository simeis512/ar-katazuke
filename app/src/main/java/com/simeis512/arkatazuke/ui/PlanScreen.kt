package com.simeis512.arkatazuke.ui

import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.simeis512.arkatazuke.plan.CleanupGuide
import com.simeis512.arkatazuke.plan.CleanupPlan
import com.simeis512.arkatazuke.scan.Decision
import com.simeis512.arkatazuke.scan.ItemKind
import com.simeis512.arkatazuke.scan.MappedItem

/** アプリ全体で1つの片付けガイド（XR 端末でないときは null） */
internal val LocalCleanupGuide = staticCompositionLocalOf<CleanupGuide?> { null }

/** 目の前に足せる置き場所の名前（よく使うもの） */
private val PLACE_PRESETS = listOf(
    "ゴミ袋（燃える）" to Decision.DISCARD,
    "ゴミ袋（資源）" to Decision.DISCARD,
    "仮置きの箱" to Decision.PUT_AWAY,
    "棚" to Decision.PUT_AWAY,
)

/**
 * ステップ3: 片付けプランの画面。片付けが苦手な人でも始めやすいよう、4つの段階に分ける。
 * 1. 仕分け: 物ごとに「しまう／捨てる／今回は対象外」を選ぶ（スキャンのとき Gemini が仮に決めてある）
 * 2. 行き先: しまう所・捨てる所を確かめ、足りなければ目の前に足す（ゴミ袋を置いた所など）
 * 3. 準備: Gemini がプランと一緒に、始める前に用意する物を挙げる
 * 4. 片付け: AR で1つずつ案内する
 */
@Composable
fun PlanScreen(modifier: Modifier = Modifier) {
    val guide = LocalCleanupGuide.current
    val scanner = LocalRoomScanner.current
    if (guide == null || scanner == null) {
        Text("片付けガイドは XR 端末（XREAL AURA など）でだけ使えます", modifier)
        return
    }
    val context = LocalContext.current
    val state by guide.state.collectAsState()
    val scan by scanner.state.collectAsState()
    // 新しいスキャンでプランが消えていれば反映する
    LaunchedEffect(Unit) { guide.refresh() }
    val plan = state.plan
    val items = scan.map.items
    val clutter = items.filter { it.kind == ItemKind.CLUTTER }
    val places = items.filter { it.kind == ItemKind.STORAGE }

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
        Text("片付けプラン", style = MaterialTheme.typography.headlineSmall)
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        state.message?.let { Text(it, style = MaterialTheme.typography.titleSmall) }

        if (state.guiding) {
            GuideCard(guide, state, plan)
        }

        if (items.isEmpty()) {
            Text("部屋スキャンで保存したマップを開いてから始めます。", style = MaterialTheme.typography.bodyMedium)
            Button(enabled = !scan.running, onClick = { withPermissions { scanner.loadPrevious() } }) { Text("前回のマップを開く") }
            return@Column
        }

        // --- 1. 仕分け ---
        StepHeader(1, "仕分け", "物ごとに、しまうか、捨てるか、今回は手を付けないかを選びます。スキャンのときに Gemini が仮に選んであります。")
        val counts = Decision.entries.associateWith { d -> clutter.count { it.decision == d } }
        Text(
            "しまう ${counts[Decision.PUT_AWAY]} ・ 捨てる ${counts[Decision.DISCARD]} ・ 対象外 ${counts[Decision.SKIP]}",
            style = MaterialTheme.typography.titleSmall,
        )
        clutter.sortedWith(compareBy({ it.decision }, { it.priority })).forEach { item ->
            DecisionRow(item, listOf(Decision.PUT_AWAY to "しまう", Decision.DISCARD to "捨てる", Decision.SKIP to "対象外")) {
                scanner.setDecision(item.id, it)
            }
        }

        HorizontalDivider()

        // --- 2. 行き先 ---
        StepHeader(2, "行き先", "しまう所と、捨てる所（ゴミ袋・ゴミ箱）を決めます。ない場所は、そこを見ながら下のボタンで足してください。")
        val needTrash = counts[Decision.DISCARD]!! > 0 && places.none { it.decision == Decision.DISCARD }
        val needPlace = counts[Decision.PUT_AWAY]!! > 0 && places.none { it.decision == Decision.PUT_AWAY }
        if (needTrash) Text("捨てる物があります。ゴミ袋を置く所を決めてください", color = MaterialTheme.colorScheme.error)
        if (needPlace) Text("しまう物があります。しまう所か、仮置きの箱を置く所を決めてください", color = MaterialTheme.colorScheme.error)
        places.forEach { place ->
            DecisionRow(place, listOf(Decision.PUT_AWAY to "しまう所", Decision.DISCARD to "捨てる所", Decision.SKIP to "使わない")) {
                scanner.setDecision(place.id, it)
            }
        }
        Text("今見ている所に足す", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PLACE_PRESETS.forEach { (name, decision) ->
                OutlinedButton(enabled = !scan.running, onClick = { withPermissions { scanner.addPlaceAtGaze(name, decision) } }) {
                    Text("＋ $name")
                }
            }
        }

        HorizontalDivider()

        // --- 3. 準備 ---
        StepHeader(3, "準備", "仕分けと行き先をもとに、Gemini が片付けの順番と、始める前に用意する物を考えます。")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(enabled = !state.planning && !scan.running, onClick = { guide.makePlan() }) {
                Text(if (plan == null) "プランを作る" else "プランを作り直す")
            }
            if (state.planning) CircularProgressIndicator()
        }
        if (plan != null) {
            Text("仕分けや行き先を変えたら、プランを作り直してください", style = MaterialTheme.typography.bodySmall)
            Text(plan.summary, style = MaterialTheme.typography.bodyMedium)
            if (plan.preparation.isNotEmpty()) {
                Text("始める前に用意する物", style = MaterialTheme.typography.titleSmall)
                plan.preparation.forEachIndexed { i, p ->
                    Row(
                        Modifier.fillMaxWidth().clickable { guide.togglePrep(i) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = p.done, onCheckedChange = { guide.togglePrep(i) })
                        Column {
                            Text(p.name, style = MaterialTheme.typography.bodyLarge)
                            if (p.note.isNotBlank()) Text(p.note, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        if (plan != null) {
            HorizontalDivider()

            // --- 4. 片付け ---
            StepHeader(4, "片付け", "今片付ける物が黄色、持っていく先が緑のラベルになり、線で結びます。物が見えないときは目の前の矢印の方を向いてください。" +
                "終わったら物のラベルか「✓ できた」をタップします。")
            if (!plan.prepDone && plan.preparation.isNotEmpty()) {
                Text("用意する物にまだチェックの付いていないものがあります（このまま始めてもかまいません）", style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.guiding) {
                    OutlinedButton(onClick = { guide.stopGuide() }) { Text("ガイドを止める") }
                } else {
                    Button(enabled = !state.planning, onClick = { guide.startGuide() }) { Text("ガイドを始める") }
                }
            }
            Text(
                "${plan.doneCount} / ${plan.tasks.size} 完了、残り目安 ${plan.tasks.filter { !it.done }.sumOf { it.minutes }} 分",
                style = MaterialTheme.typography.titleSmall,
            )
            plan.tasks.forEachIndexed { i, task ->
                val selected = state.guiding && state.current == i
                Card(
                    Modifier.fillMaxWidth().clickable { guide.select(i) },
                    colors = if (selected) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                    else CardDefaults.cardColors(),
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Text(
                            "${if (task.done) "✓" else "${i + 1}."} ${task.title}（${task.minutes}分）",
                            style = MaterialTheme.typography.titleSmall,
                            color = if (task.done) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurface,
                        )
                        if (task.destination.isNotBlank()) Text("→ ${task.destination}", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Text("タスクをタップすると、そのタスクを案内します（終わったタスクはまだに戻ります）", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun StepHeader(number: Int, title: String, description: String) {
    Text("$number. $title", style = MaterialTheme.typography.titleLarge)
    Text(description, style = MaterialTheme.typography.bodyMedium)
}

/** 物や置き場所1つと、扱いを選ぶチップ */
@Composable
private fun DecisionRow(item: MappedItem, options: List<Pair<Decision, String>>, onSelect: (Decision) -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            val photo = if (item.keyframeId >= 0) "  📷${item.keyframeId + 1}" else "（手で追加）"
            Text("${item.name}$photo", style = MaterialTheme.typography.titleSmall)
            if (item.kind == ItemKind.CLUTTER && item.suggestedAction.isNotBlank()) {
                Text(item.suggestedAction, style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                options.forEach { (decision, label) ->
                    FilterChip(selected = item.decision == decision, onClick = { onSelect(decision) }, label = { Text(label) })
                }
            }
        }
    }
}

/** ガイド中の今のタスク */
@Composable
private fun GuideCard(guide: CleanupGuide, state: CleanupGuide.State, plan: CleanupPlan?) {
    val current = state.current?.let { plan?.tasks?.getOrNull(it) } ?: return
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("いまのタスク（${state.current!! + 1} / ${plan!!.tasks.size}）", style = MaterialTheme.typography.labelLarge)
            Text(current.title, style = MaterialTheme.typography.headlineSmall)
            if (current.instruction.isNotBlank()) Text(current.instruction, style = MaterialTheme.typography.bodyMedium)
            if (current.destination.isNotBlank()) {
                Text(
                    "行き先: ${current.destination}" + if (current.destinationId == null) "（マップにないので線は出ません）" else "",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { guide.complete() }) { Text("できた") }
                OutlinedButton(onClick = { guide.skip() }) { Text("あとにする") }
                OutlinedButton(onClick = { guide.stopGuide() }) { Text("止める") }
            }
        }
    }
}
