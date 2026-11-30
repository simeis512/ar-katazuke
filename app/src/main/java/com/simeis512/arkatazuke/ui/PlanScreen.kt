package com.simeis512.arkatazuke.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.simeis512.arkatazuke.plan.CleanupGuide

/** アプリ全体で1つの片付けガイド（XR 端末でないときは null） */
internal val LocalCleanupGuide = staticCompositionLocalOf<CleanupGuide?> { null }

/**
 * ステップ3: 片付けプランの画面。保存したマップから Gemini にプランを作らせ、AR で1つずつ案内する。
 */
@Composable
fun PlanScreen(modifier: Modifier = Modifier) {
    val guide = LocalCleanupGuide.current
    if (guide == null) {
        Text("片付けガイドは XR 端末（XREAL AURA など）でだけ使えます", modifier)
        return
    }
    val state by guide.state.collectAsState()
    // 新しいスキャンでプランが消えていれば反映する
    LaunchedEffect(Unit) { guide.refresh() }
    val plan = state.plan

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("片付けプラン", style = MaterialTheme.typography.headlineSmall)
        Text(
            "部屋スキャンで保存したマップから、Gemini が片付けの順番を決めます。" +
                "ガイドを始めると、今片付ける物が黄色、持っていく先が緑のラベルになり、線で結びます。" +
                "物が見えないときは目の前の矢印の方を向いてください。終わったら物の上の「✓ できた」をタップします。",
            style = MaterialTheme.typography.bodyMedium,
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(enabled = !state.planning, onClick = { guide.makePlan() }) {
                Text(if (plan == null) "プランを作る" else "プランを作り直す")
            }
            if (plan != null) {
                if (state.guiding) {
                    OutlinedButton(onClick = { guide.stopGuide() }) { Text("ガイドを止める") }
                } else {
                    Button(enabled = !state.planning, onClick = { guide.startGuide() }) { Text("ガイドを始める") }
                }
            }
            if (state.planning) CircularProgressIndicator()
        }

        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        state.message?.let { Text(it, style = MaterialTheme.typography.titleSmall) }

        if (plan != null) {
            val current = state.current?.let { plan.tasks.getOrNull(it) }
            if (state.guiding && current != null) {
                Card(
                    Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("いまのタスク（${state.current!! + 1} / ${plan.tasks.size}）", style = MaterialTheme.typography.labelLarge)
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
                        }
                    }
                }
            }

            Text(
                "${plan.summary}（${plan.doneCount} / ${plan.tasks.size} 完了、目安 ${plan.tasks.filter { !it.done }.sumOf { it.minutes }} 分）",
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
