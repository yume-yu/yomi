package com.yumeyu.yomi

import android.app.TimePickerDialog
import android.text.format.DateFormat
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** 「定時に作る」のページ。予約の一覧と追加。読み上げタブの時計のボタンから開く */
@Composable
fun ScheduleScreen(voices: List<String>, onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember { ScheduleStore.get(context) }
    val schedules by store.schedules.collectAsState()
    /** 編集中の予約。null なら閉じている */
    var editing by remember { mutableStateOf<ScriptSchedule?>(null) }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← 戻る") }
            Text("定時に作る", style = MaterialTheme.typography.titleMedium)
        }
        Column(
            modifier = Modifier
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ScheduleList(store, schedules, onEdit = { editing = it })
        }
    }

    editing?.let { s ->
        ScheduleDialog(
            initial = s,
            voices = voices,
            isNew = schedules.none { it.id == s.id },
            onSave = { store.save(it); editing = null },
            onDelete = { store.delete(s.id); editing = null },
            onRunNow = {
                store.save(it)
                ScriptService.startScheduled(context, it)
                Toast.makeText(context, "台本の作成を始めました", Toast.LENGTH_SHORT).show()
                editing = null
            },
            onDismiss = { editing = null },
        )
    }
}

@Composable
private fun ScheduleList(
    store: ScheduleStore,
    schedules: List<ScriptSchedule>,
    onEdit: (ScriptSchedule) -> Unit,
) {
    val context = LocalContext.current
    Text(
        "決めた時刻に台本を作り、そのままエピソードにして音声まで作ります。できたら通知でお知らせします。",
        style = MaterialTheme.typography.bodySmall,
    )
    if (!canUseExactAlarms(context)) {
        Text(
            "正確なアラームが許可されていないので、時刻が遅れたり、作成を始められなかったりすることがあります。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    schedules.forEach { s ->
        ScheduleCard(
            schedule = s,
            onToggle = { store.save(s.copy(enabled = it)) },
            onClick = { onEdit(s) },
        )
    }
    OutlinedButton(onClick = { onEdit(ScriptSchedule(material = "")) }) { Text("予約を追加") }
}

@Composable
private fun ScheduleCard(schedule: ScriptSchedule, onToggle: (Boolean) -> Unit, onClick: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "${schedule.timeLabel} · ${schedule.daysLabel}",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    "${schedule.mode.label}（${schedule.voicesLabel}）",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    schedule.material.ifBlank { "（題材が空です）" },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (schedule.enabled) {
                    Text(
                        "次は " + DateFormat.format("M/d(E) H:mm", schedule.nextTriggerAt()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Switch(checked = schedule.enabled, onCheckedChange = onToggle)
        }
    }
}

@Composable
private fun ScheduleDialog(
    initial: ScriptSchedule,
    voices: List<String>,
    isNew: Boolean,
    onSave: (ScriptSchedule) -> Unit,
    onDelete: () -> Unit,
    onRunNow: (ScriptSchedule) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val settings = remember { Settings(context) }
    var s by remember { mutableStateOf(initial) }
    var confirmDelete by remember { mutableStateOf(false) }
    val model = settings.owuiModel(s.mode)
    val valid = s.material.isNotBlank() && model.isNotBlank()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) "予約を追加" else "予約を編集") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("時刻", modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = {
                        TimePickerDialog(
                            context,
                            { _, h, m -> s = s.copy(hour = h, minute = m) },
                            s.hour, s.minute, true,
                        ).show()
                    }) { Text(s.timeLabel, style = MaterialTheme.typography.titleMedium) }
                }
                Text("曜日（選ばなければ毎日）", style = MaterialTheme.typography.bodySmall)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ScriptSchedule.DAY_ORDER.forEach { d ->
                        FilterChip(
                            selected = d in s.days,
                            onClick = { s = s.copy(days = if (d in s.days) s.days - d else s.days + d) },
                            label = { Text(ScriptSchedule.DAY_NAMES.getValue(d)) },
                        )
                    }
                }
                Text("形式", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Script.Mode.entries.forEach { m ->
                        FilterChip(selected = s.mode == m, onClick = { s = s.copy(mode = m) }, label = { Text(m.label) })
                    }
                }
                if (model.isBlank()) {
                    Text(
                        "設定で${s.mode.label}用のモデルを選んでください。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (s.mode == Script.Mode.Dialogue) {
                    Text("A（案内役）の声", style = MaterialTheme.typography.bodySmall)
                    VoiceChips(voices = voices, selected = s.voiceA, onSelect = { s = s.copy(voiceA = it) })
                    Text("B（聞き手）の声", style = MaterialTheme.typography.bodySmall)
                    VoiceChips(voices = voices, selected = s.voiceB, onSelect = { s = s.copy(voiceB = it) })
                } else {
                    Text("声", style = MaterialTheme.typography.bodySmall)
                    VoiceChips(voices = voices, selected = s.voice, onSelect = { s = s.copy(voice = it) })
                }
                OutlinedTextField(
                    value = s.material,
                    onValueChange = { s = s.copy(material = it) },
                    label = { Text("題材") },
                    placeholder = { Text("例: 昨日のニュースをまとめて") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onRunNow(s) }, enabled = valid) { Text("今すぐ試す") }
                    if (!isNew) {
                        TextButton(
                            onClick = { confirmDelete = true },
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) { Text("削除") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(s) }, enabled = s.material.isNotBlank()) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("やめる") }
        },
    )

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("予約を削除しますか？") },
            text = { Text("${s.timeLabel} · ${s.daysLabel} · ${s.material.take(40)}") },
            confirmButton = {
                TextButton(
                    onClick = { confirmDelete = false; onDelete() },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("削除") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("やめる") }
            },
        )
    }
}
