package com.yumeyu.yomi

import android.content.Context
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import android.text.format.DateFormat
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.FilledIconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.compose.foundation.background
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.RadioButton
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp

enum class GenStatus { Idle, Queued, Generating }

fun genStatus(episode: Episode, pending: List<String>): GenStatus = when {
    pending.firstOrNull() == episode.id -> GenStatus.Generating
    episode.id in pending -> GenStatus.Queued
    else -> GenStatus.Idle
}

/** 一覧とページで共通の操作 */
class EpisodeActions(private val context: Context, private val store: EpisodeStore) {
    fun play(episode: Episode) {
        // 途中までのものは、聞きながら続きを作る
        if (!episode.isComplete && episode.id !in store.pending.value) {
            GenerateService.enqueue(context, episode.id)
        }
        SpeakService.playEpisode(context, episode.id)
    }

    fun pause() = SpeakService.pause(context)

    /** 直前に飛ばした先と時刻。再生位置の知らせは 0.5 秒ごとなので、続けて押したときはこちらを起点にする */
    private var lastSkip: Pair<Long, Long>? = null

    /** 今の位置から deltaMs だけ進める・戻す */
    fun skip(episode: Episode, deltaMs: Long) {
        val now = System.currentTimeMillis()
        val p = SpeakService.playback.value?.takeIf { it.episodeId == episode.id }
        val from = lastSkip?.takeIf { now - it.second < 1_000 }?.first
            ?: p?.let { episode.globalPositionMs(it.index, it.positionMs) }
            ?: episode.resumeGlobalMs
        val target = (from + deltaMs).coerceIn(0, (episode.readyDurationMs - 500).coerceAtLeast(0))
        lastSkip = target to now
        seek(episode, target)
    }

    /** エピソード全体での位置に移動する。再生していなければ「続きから」の位置を変える */
    fun seek(episode: Episode, globalMs: Long) {
        val (index, position) = episode.locate(globalMs)
        if (SpeakService.playback.value?.episodeId == episode.id) {
            SpeakService.seek(context, episode.id, index, position)
        } else {
            store.update(episode.id) { it.copy(resumeIndex = index, resumePositionMs = position) }
        }
    }

    /** その位置から再生する（スクリプトのタップ用） */
    fun playFrom(episode: Episode, globalMs: Long) {
        seek(episode, globalMs)
        val p = SpeakService.playback.value
        if (p?.episodeId != episode.id || !p.isPlaying) play(episode)
    }

    /** 作り直したチャンクを、新しい音声で頭から聞く */
    fun restartFrom(episode: Episode, index: Int) = SpeakService.playEpisode(context, episode.id, startIndex = index)

    fun generate(episode: Episode) = GenerateService.enqueue(context, episode.id)

    fun cancel(episode: Episode) = GenerateService.cancel(context, episode.id)

    /** 音声をすべて今の読み辞書で作り直す。聞いている途中なら止める */
    fun regenerateAll(episode: Episode) {
        if (episode.id in store.pending.value) return
        if (SpeakService.playingEpisodeId.value == episode.id) SpeakService.stop(context)
        store.resetAudio(episode.id) ?: return
        GenerateService.enqueue(context, episode.id)
    }

    fun delete(episode: Episode) {
        if (SpeakService.playingEpisodeId.value == episode.id) SpeakService.stop(context)
        if (episode.id in store.pending.value) GenerateService.cancel(context, episode.id)
        store.delete(episode.id)
    }
}

// ---- 一覧 ----

@Composable
fun EpisodesTab(
    episodes: List<Episode>,
    pending: List<String>,
    playback: PlaybackInfo?,
    listState: LazyListState,
    actions: EpisodeActions,
    onOpen: (Episode) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var importing by remember { mutableStateOf(false) }
    // EPUB を正しい種類で渡さないファイルアプリもあるので、zip や不明な種類も選べるようにしておく
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        importing = true
        scope.launch {
            try {
                val result = Epub.import(context, uri)
                val msg = if (result.existing) "このエピソードはすでにあります" else "読み込みました"
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                onOpen(result.episode)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(context, "読み込めませんでした: ${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                importing = false
            }
        }
    }
    if (importing) {
        AlertDialog(
            onDismissRequest = {},
            properties = androidx.compose.ui.window.DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
            title = { Text("EPUB を読み込んでいます") },
            text = { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) },
            confirmButton = {},
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (episodes.isEmpty()) "「読み上げる」か「作るだけ」で作ったものがここに残ります。" else "",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = {
                picker.launch(arrayOf("application/epub+zip", "application/zip", "application/octet-stream"))
            }) { Text("EPUB を読み込む") }
        }
        EpisodeList(episodes, pending, playback, listState, actions, onOpen)
    }
}

@Composable
private fun EpisodeList(
    episodes: List<Episode>,
    pending: List<String>,
    playback: PlaybackInfo?,
    listState: LazyListState,
    actions: EpisodeActions,
    onOpen: (Episode) -> Unit,
) {
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(episodes, key = { it.id }) { episode ->
            EpisodeCard(
                episode = episode,
                status = genStatus(episode, pending),
                playback = playback?.takeIf { it.episodeId == episode.id },
                actions = actions,
                onOpen = { onOpen(episode) },
            )
        }
    }
}

@Composable
private fun EpisodeCard(
    episode: Episode,
    status: GenStatus,
    playback: PlaybackInfo?,
    actions: EpisodeActions,
    onOpen: () -> Unit,
) {
    Card(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                (if (playback?.isPlaying == true) "▶ " else "") + episode.title,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(describe(episode, status), style = MaterialTheme.typography.bodySmall)
            EpisodeSeekBar(episode, playback, onSeek = null)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                PlayPauseButton(episode, playback, actions, primary = false)
                GenerateButton(episode, status, actions)
            }
        }
    }
}

// ---- エピソードのページ ----

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun EpisodeScreen(
    episode: Episode,
    status: GenStatus,
    playback: PlaybackInfo?,
    actions: EpisodeActions,
    onBack: () -> Unit,
    onRestoreText: () -> Unit,
) {
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmRegenerate by remember { mutableStateOf(false) }
    /** 書き出し中の形式と進み具合。null なら書き出していない */
    var exporting by remember { mutableStateOf<ExportProgress?>(null) }
    var exportJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var choosingExport by remember { mutableStateOf(false) }

    var menuOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    fun startExport(format: Export.Format) {
        exporting = ExportProgress(format, 0, episode.chunks.size)
        exportJob = scope.launch {
            val msg = try {
                "ダウンロードに保存しました: " +
                    Export.saveToDownloads(context, episode, format) { done, total ->
                        exporting = ExportProgress(format, done, total)
                    }
            } catch (e: CancellationException) {
                "保存をやめました"
            } catch (e: Exception) {
                "保存できませんでした: ${e.message}"
            }
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            exporting = null
            exportJob = null
        }
    }
    /** 読みを直している段落。null なら閉じている */
    var fixIndex by remember { mutableStateOf<Int?>(null) }

    // 再生中の段落にスクリプトを追従させる。自分でスクロールしたら追従をやめ、
    // 段落のタップや「再生位置へ」で戻す
    val scriptState = rememberLazyListState()
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(scriptState) {
        scriptState.interactionSource.interactions.collect {
            if (it is DragInteraction.Start) follow = false
        }
    }
    val currentIndex = playback?.index
    LaunchedEffect(currentIndex, follow) {
        if (!follow || currentIndex == null || currentIndex !in episode.chunks.indices) return@LaunchedEffect
        // 今の段落を上から 1/5 くらいの所に置き、前の段落も少し見えるようにする
        val offset = -scriptState.layoutInfo.viewportSize.height / 5
        scriptState.animateScrollToItem(currentIndex, offset)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← 一覧") }
        }
        // プレイヤー部分は固定し、スクリプトだけをスクロールさせる
        Column(
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                episode.title,
                style = MaterialTheme.typography.titleLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Column {
                Text(describe(episode, status), style = MaterialTheme.typography.bodyMedium)
                episode.error?.let {
                    Text(
                        "直前の作成は失敗しました: $it",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            EpisodeSeekBar(episode, playback, onSeek = { actions.seek(episode, it) })
            Box(modifier = Modifier.fillMaxWidth()) {
                PlayerControls(episode, playback, actions, modifier = Modifier.align(Alignment.Center))
                Box(modifier = Modifier.align(Alignment.CenterEnd)) {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Filled.MoreVert, contentDescription = "その他")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("入力欄へ") },
                            onClick = { menuOpen = false; onRestoreText() },
                        )
                        DropdownMenuItem(
                            text = { Text("書き出す…") },
                            enabled = episode.isComplete && exporting == null,
                            onClick = { menuOpen = false; choosingExport = true },
                        )
                        DropdownMenuItem(
                            text = { Text("音声を作り直す") },
                            enabled = status == GenStatus.Idle && episode.ready > 0,
                            onClick = { menuOpen = false; confirmRegenerate = true },
                        )
                        DropdownMenuItem(
                            text = { Text("削除", color = MaterialTheme.colorScheme.error) },
                            onClick = { menuOpen = false; confirmDelete = true },
                        )
                    }
                }
            }
            GenerateButton(episode, status, actions)
            Row(
                modifier = Modifier.padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("スクリプト", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "タップするとそこから再生、長押しで読みを直します。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (!follow && currentIndex != null) {
                    TextButton(onClick = { follow = true }) { Text("再生位置へ") }
                }
            }
        }
        // ここから下（スクリプト）だけがスクロールする
        HorizontalDivider()
        LazyColumn(
            state = scriptState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(episode.chunks) { index, chunk ->
                // 掛け合いでは、話し手が変わるところに声の名前を出す
                if (episode.isDialogue && (index == 0 || episode.voiceOf(index) != episode.voiceOf(index - 1))) {
                    Text(
                        episode.voiceOf(index),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                val ready = index < episode.ready
                val current = playback?.index == index
                Text(
                    chunk,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .then(
                            if (current) Modifier.background(MaterialTheme.colorScheme.secondaryContainer)
                            else Modifier
                        )
                        .then(
                            if (ready) Modifier.combinedClickable(
                                onClick = {
                                    follow = true
                                    actions.playFrom(episode, episode.chunkStartMs(index))
                                },
                                onLongClick = { fixIndex = index },
                                onLongClickLabel = "読みを直す",
                            ) else Modifier
                        )
                        .alpha(if (ready) 1f else 0.4f)
                        .padding(8.dp),
                )
            }
        }
    }

    fixIndex?.let { index ->
        FixReadingDialog(
            episode = episode,
            index = index,
            onDismiss = { fixIndex = null },
            onFixed = {
                fixIndex = null
                actions.restartFrom(episode, index)
            },
        )
    }

    if (choosingExport) {
        ExportChooser(
            onChoose = { choosingExport = false; startExport(it) },
            onDismiss = { choosingExport = false },
        )
    }

    exporting?.let { p ->
        ExportProgressDialog(p, onCancel = { exportJob?.cancel() })
    }

    if (confirmRegenerate) {
        AlertDialog(
            onDismissRequest = { confirmRegenerate = false },
            title = { Text("音声を作り直しますか？") },
            text = {
                Text(
                    "今の読み辞書で、すべての段落の音声を作り直します。今の音声は消え、" +
                        "作り直した段落から順に聞けるようになります。"
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmRegenerate = false; actions.regenerateAll(episode) }) {
                    Text("作り直す")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRegenerate = false }) { Text("やめる") }
            },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("削除しますか？") },
            text = { Text(episode.title) },
            confirmButton = {
                TextButton(
                    onClick = { confirmDelete = false; actions.delete(episode) },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("削除") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("やめる") }
            },
        )
    }
}

// ---- 部品 ----

/**
 * 書き出す形式を選ぶダイアログ。「何を入れるか（音声だけ・台本付きの EPUB）」と
 * 「音声の形式（Opus・AAC）」の組み合わせで選ぶ
 */
@Composable
private fun ExportChooser(onChoose: (Export.Format) -> Unit, onDismiss: () -> Unit) {
    var epub by remember { mutableStateOf(false) }
    var aac by remember { mutableStateOf(false) }
    val format = when {
        epub && aac -> Export.Format.EpubAac
        epub -> Export.Format.EpubOpus
        aac -> Export.Format.M4a
        else -> Export.Format.Ogg
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("書き出す") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("中身", style = MaterialTheme.typography.titleSmall)
                ChoiceRow("音声だけ", "1 本の音声ファイル", selected = !epub) { epub = false }
                ChoiceRow("台本と音声（EPUB）", "段落ごとの時刻付き。Yomi 同士の受け渡しや Apple Books 用", selected = epub) { epub = true }
                Spacer(Modifier.height(8.dp))
                Text("音声の形式", style = MaterialTheme.typography.titleSmall)
                ChoiceRow("Opus", "小さく、すぐ終わる。Apple の端末では再生できないことがある", selected = !aac) { aac = false }
                ChoiceRow("AAC", "iPhone や Mac でも再生できる。サイズは約 2 倍で、変換に時間がかかる", selected = aac) { aac = true }
                Spacer(Modifier.height(8.dp))
                Text(
                    "端末の「ダウンロード」に .${format.extension} で保存します。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = { TextButton(onClick = { onChoose(format) }) { Text("書き出す") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("やめる") } },
    )
}

@Composable
private fun ChoiceRow(label: String, description: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .selectable(selected = selected, onClick = onClick, role = Role.RadioButton)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(modifier = Modifier.padding(start = 8.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(description, style = MaterialTheme.typography.bodySmall)
        }
    }
}

data class ExportProgress(val format: Export.Format, val done: Int, val total: Int)

/**
 * 書き出し中に画面を覆うダイアログ。M4A の変換は数十秒かかり、ページを離れると止まるので、
 * 終わるまでほかの操作をさせない（戻るボタンやダイアログの外のタップでも閉じない）
 */
@Composable
private fun ExportProgressDialog(progress: ExportProgress, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        properties = androidx.compose.ui.window.DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
        title = { Text("${progress.format.label} で保存しています") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (progress.format.converts) {
                    LinearProgressIndicator(
                        progress = { if (progress.total == 0) 0f else progress.done.toFloat() / progress.total },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "変換中 ${progress.done} / ${progress.total} 段落",
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onCancel) { Text("やめる") }
        },
    )
}

/**
 * エピソード全体を 1 本の時間軸にしたシークバー。
 * 再生中はその位置、再生していなければ「続きから」の位置を表示する。
 * 作成中は、できている分の長さが全体になる。
 *
 * [onSeek] が null なら動かせない（一覧のカード用。表示だけのバーにする）。
 */
// 太さを変えるためにトラックとつまみを差し替える Slider は、Material3 1.3 時点で実験的 API
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EpisodeSeekBar(episode: Episode, playback: PlaybackInfo?, onSeek: ((Long) -> Unit)?) {
    val total = episode.readyDurationMs
    val current = (playback?.let { episode.globalPositionMs(it.index, it.positionMs) }
        ?: episode.resumeGlobalMs).coerceIn(0, total.coerceAtLeast(0))
    // ドラッグ中は再生位置の更新で動かされないよう、指の位置を優先する
    var dragging by remember { mutableStateOf<Float?>(null) }

    Column {
        if (onSeek == null) {
            LinearProgressIndicator(
                progress = { if (total > 0) current.toFloat() / total else 0f },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp)
                    .height(SEEK_TRACK_HEIGHT),
            )
        } else {
            val interactionSource = remember { MutableInteractionSource() }
            Slider(
                value = dragging ?: current.toFloat(),
                onValueChange = { dragging = it },
                onValueChangeFinished = {
                    dragging?.let { onSeek(it.toLong()) }
                    dragging = null
                },
                valueRange = 0f..total.coerceAtLeast(1).toFloat(),
                enabled = total > 0,
                interactionSource = interactionSource,
                // 既定（トラック 16dp・つまみ 44dp）の半分の太さにする
                thumb = {
                    SliderDefaults.Thumb(
                        interactionSource = interactionSource,
                        enabled = total > 0,
                        thumbSize = DpSize(4.dp, SEEK_THUMB_HEIGHT),
                    )
                },
                track = { state ->
                    SliderDefaults.Track(
                        sliderState = state,
                        enabled = total > 0,
                        modifier = Modifier.height(SEEK_TRACK_HEIGHT),
                    )
                },
            )
        }
        Row(modifier = Modifier.fillMaxWidth()) {
            Text(
                formatClock(dragging?.toLong() ?: current),
                style = MaterialTheme.typography.labelSmall,
            )
            Spacer(Modifier.weight(1f))
            Text(
                formatClock(total) + if (episode.isComplete) "" else "（作成中の分まで）",
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

private val SEEK_TRACK_HEIGHT = 8.dp
private val SEEK_THUMB_HEIGHT = 22.dp

@Composable
private fun PlayPauseButton(
    episode: Episode,
    playback: PlaybackInfo?,
    actions: EpisodeActions,
    primary: Boolean,
) {
    val playing = playback?.isPlaying == true
    val label = when {
        playing -> "一時停止"
        playback != null -> "再生" // 一時停止中。その場から再開する
        episode.resumeIndex > 0 || episode.resumePositionMs > 0 -> "続きから"
        else -> "再生"
    }
    val onClick = { if (playing) actions.pause() else actions.play(episode) }
    if (primary) Button(onClick = onClick) { Text(label) }
    else TextButton(onClick = onClick) { Text(label) }
}

@Composable
private fun PlayerControls(
    episode: Episode,
    playback: PlaybackInfo?,
    actions: EpisodeActions,
    modifier: Modifier = Modifier,
) {
    val playing = playback?.isPlaying == true
    val canPlay = episode.ready > 0
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = { actions.skip(episode, -SKIP_MS) }, enabled = canPlay, modifier = Modifier.size(56.dp)) {
            Icon(YomiIcons.Replay10, contentDescription = "10 秒戻す", modifier = Modifier.size(36.dp))
        }
        FilledIconButton(
            onClick = { if (playing) actions.pause() else actions.play(episode) },
            modifier = Modifier.size(56.dp),
        ) {
            Icon(
                if (playing) YomiIcons.Pause else Icons.Filled.PlayArrow,
                contentDescription = if (playing) "一時停止" else "再生",
                modifier = Modifier.size(36.dp),
            )
        }
        IconButton(onClick = { actions.skip(episode, SKIP_MS) }, enabled = canPlay, modifier = Modifier.size(56.dp)) {
            Icon(YomiIcons.Forward10, contentDescription = "10 秒送る", modifier = Modifier.size(36.dp))
        }
    }
}

private const val SKIP_MS = 10_000L

@Composable
private fun GenerateButton(episode: Episode, status: GenStatus, actions: EpisodeActions) {
    when {
        status != GenStatus.Idle -> TextButton(onClick = { actions.cancel(episode) }) { Text("作成をキャンセル") }
        !episode.isComplete -> TextButton(onClick = { actions.generate(episode) }) { Text("続きを作る") }
    }
}

private fun describe(episode: Episode, status: GenStatus): String {
    val date = DateFormat.format("M/d HH:mm", episode.createdAt)
    val progress = "${episode.ready}/${episode.chunks.size}"
    val state = when {
        status == GenStatus.Generating -> "作成中 $progress"
        status == GenStatus.Queued -> "作成待ち $progress"
        episode.error != null -> "失敗 $progress"
        !episode.isComplete -> "途中まで $progress"
        else -> formatDuration(episode.readyDurationMs)
    }
    return "$date · ${episode.voicesLabel} · $state · ${formatSize(episode.readySizeBytes)}"
}

/** Android の「ファイル」アプリと同じく 1000 区切りで表す */
private fun formatSize(bytes: Long): String = when {
    bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1_000_000.0)
    bytes >= 1_000 -> "${bytes / 1_000} KB"
    else -> "$bytes B"
}

private fun formatDuration(ms: Long): String {
    val s = ms / 1000
    return if (s >= 60) "${s / 60}分${s % 60}秒" else "${s}秒"
}

private fun formatClock(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}
