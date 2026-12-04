package com.yumeyu.yomi

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import android.text.format.DateFormat
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.ui.text.style.TextOverflow
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Button
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.input.PasswordVisualTransformation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    /** 共有で受け取った文章。開いている最中に共有されても入力欄を差し替えられるよう、連番を付ける */
    private val shared = mutableStateOf(Shared(0, ""))
    private val openRequest = mutableStateOf(OpenRequest(0, null))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        receiveShared(intent)
        receiveOpenEpisode(intent)
        // 予約のアラームを入れ直す（アプリの更新直後などに抜けていても、開けば戻る）
        ScheduleStore.get(this).armAll()
        // 前回の台本の作成が終わる前にアプリが落ちていたら、続きを待つ（生成は OpenWebUI 側で続いている）
        ScriptService.resumeIfPending(this)

        val settings = Settings(this)
        val store = EpisodeStore.get(this)
        setContent {
            YomiTheme {
                MainScreen(settings, store, shared.value, openRequest.value)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receiveShared(intent)
        receiveOpenEpisode(intent)
    }

    private fun receiveOpenEpisode(intent: Intent?) {
        val id = intent?.getStringExtra(EXTRA_OPEN_EPISODE) ?: return
        openRequest.value = OpenRequest(openRequest.value.seq + 1, id)
    }

    companion object {
        private const val EXTRA_OPEN_EPISODE = "open_episode"

        /** 通知から、そのエピソードのページを開く */
        fun openEpisodeIntent(context: Context, id: String): PendingIntent = PendingIntent.getActivity(
            context, id.hashCode(),
            Intent(context, MainActivity::class.java).putExtra(EXTRA_OPEN_EPISODE, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun receiveShared(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        shared.value = Shared(shared.value.seq + 1, text)
    }
}

data class Shared(val seq: Int, val text: String)

/** 通知などから「このエピソードを開いて」と頼まれたもの */
data class OpenRequest(val seq: Int, val id: String?)

@Composable
fun YomiTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val colors = when {
        Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(context)
        Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors, content = content)
}

private const val CLIP_PREVIEW_MAX = 100
private const val TAB_INPUT = 0
private const val TAB_EPISODES = 1

@Composable
private fun MainScreen(settings: Settings, store: EpisodeStore, shared: Shared, openRequest: OpenRequest) {
    val context = LocalContext.current
    var text by rememberSaveable { mutableStateOf(shared.text) }
    var voice by rememberSaveable { mutableStateOf(settings.voice) }
    var server by rememberSaveable { mutableStateOf(settings.serverUrl) }
    var model by rememberSaveable { mutableStateOf(settings.model) }
    remember { Voices.init(context) }
    val voices by Voices.list.collectAsState()
    /** 保存済みのサーバーとモデル。変わったら声の一覧を聞き直す */
    var savedServer by remember { mutableStateOf(settings.serverUrl) }
    var savedModel by remember { mutableStateOf(settings.model) }
    LaunchedEffect(savedServer, savedModel) { Voices.refresh(context, savedServer, savedModel) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showSchedules by rememberSaveable { mutableStateOf(false) }
    var tab by rememberSaveable { mutableIntStateOf(TAB_INPUT) }
    /** 開いているエピソードのページ。null なら一覧 */
    var openId by rememberSaveable { mutableStateOf<String?>(null) }

    // 画面の回転などで作り直されたときに上書きしないよう、処理済みの連番を覚えておく
    var sharedSeq by rememberSaveable { mutableStateOf(shared.seq) }
    LaunchedEffect(shared.seq) {
        if (shared.seq != sharedSeq) {
            sharedSeq = shared.seq
            text = shared.text
            tab = TAB_INPUT
            openId = null
            showSettings = false
            showSchedules = false
        }
    }
    var openSeq by rememberSaveable { mutableStateOf(0) }
    LaunchedEffect(openRequest.seq) {
        if (openRequest.seq != openSeq) {
            openSeq = openRequest.seq
            openRequest.id?.let {
                tab = TAB_EPISODES
                showSettings = false
                showSchedules = false
                openId = it
            }
        }
    }

    val episodes by store.episodes.collectAsState()
    val pending by store.pending.collectAsState()
    val playback by SpeakService.playback.collectAsState()

    val actions = remember(context, store) {
        EpisodeActions(context, store)
    }

    // LazyColumn は先頭に項目が増えても今見えている項目を保つので、新しいエピソードが画面外に隠れる。
    // 新しいエピソードが増えていたら、エピソードタブを開いたときに先頭までスクロールする
    val listState = rememberLazyListState()
    val newestId = episodes.firstOrNull()?.id
    var scrolledFor by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(newestId, tab, openId) {
        if (tab == TAB_EPISODES && openId == null && newestId != null && newestId != scrolledFor) {
            listState.scrollToItem(0)
            scrolledFor = newestId
        }
    }

    fun save() {
        settings.voice = voice
        settings.serverUrl = server
        settings.model = model
        savedServer = settings.serverUrl
        savedModel = settings.model
    }

    /** 入力欄の文章からエピソードを作り、作成を始める。play なら作れた所から再生もする */
    fun createEpisode(play: Boolean) {
        save()
        val episode = store.create(text, settings.model, settings.voice, settings.voiceA, settings.voiceB) ?: return
        GenerateService.enqueue(context, episode.id)
        if (play) SpeakService.playEpisode(context, episode.id)
        tab = TAB_EPISODES
        openId = null
    }

    val opened = openId?.let { id -> episodes.firstOrNull { it.id == id } }
    // 開いていたエピソードが削除されたら一覧に戻る
    // （同じフレームで openId が変わっていることがあるので、組み立て時の opened ではなく今の openId で確かめる）
    LaunchedEffect(openId, opened) {
        val id = openId
        if (id != null && store.get(id) == null) openId = null
    }
    BackHandler(enabled = openId != null) { openId = null }
    BackHandler(enabled = openId == null && showSettings) { showSettings = false }
    BackHandler(enabled = openId == null && showSchedules) { showSchedules = false }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .imePadding()
                .fillMaxSize(),
        ) {
            if (opened != null) {
                EpisodeScreen(
                    episode = opened,
                    status = genStatus(opened, pending),
                    playback = playback?.takeIf { it.episodeId == opened.id },
                    actions = actions,
                    onBack = { openId = null },
                    onRestoreText = {
                        text = opened.text
                        tab = TAB_INPUT
                        openId = null
                    },
                )
                return@Column
            }
            if (showSchedules) {
                ScheduleScreen(voices = voices, onBack = { showSchedules = false })
                return@Column
            }
            if (showSettings) {
                SettingsScreen(
                    settings = settings,
                    voices = voices,
                    server = server,
                    onServerChange = { server = it },
                    model = model,
                    onModelChange = { model = it },
                    onSave = {
                        save()
                        Toast.makeText(context, "保存しました", Toast.LENGTH_SHORT).show()
                    },
                    onClearCache = {
                        TtsClient.clearCache(context)
                        Toast.makeText(context, "キャッシュを削除しました", Toast.LENGTH_SHORT).show()
                    },
                    onBack = { showSettings = false },
                )
                return@Column
            }

            TabRow(selectedTabIndex = tab) {
                Tab(selected = tab == TAB_INPUT, onClick = { tab = TAB_INPUT }, text = { Text("読み上げ") })
                Tab(
                    selected = tab == TAB_EPISODES,
                    onClick = { tab = TAB_EPISODES },
                    text = {
                        Text("エピソード（${episodes.size}）" + if (pending.isNotEmpty()) "・作成中" else "")
                    },
                )
            }
            when (tab) {
                TAB_INPUT -> InputTab(
                    settings = settings,
                    text = text,
                    onTextChange = { text = it },
                    voices = voices,
                    voice = voice,
                    onVoiceSelect = { voice = it; settings.voice = it },
                    onOpenSettings = { showSettings = true },
                    onOpenSchedules = { showSchedules = true },
                    onSpeak = { createEpisode(play = true) },
                    onSpeakOnce = {
                        save()
                        SpeakService.speak(context, text)
                    },
                    onGenerateOnly = {
                        createEpisode(play = false)
                        Toast.makeText(context, "作成を始めました", Toast.LENGTH_SHORT).show()
                    },
                    onStop = { SpeakService.stop(context) },
                )
                else -> EpisodesTab(
                    episodes = episodes,
                    pending = pending,
                    playback = playback,
                    listState = listState,
                    actions = actions,
                    onOpen = { openId = it.id },
                )
            }
        }
    }
}

@Composable
private fun InputTab(
    settings: Settings,
    text: String,
    onTextChange: (String) -> Unit,
    voices: List<String>,
    voice: String,
    onVoiceSelect: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSchedules: () -> Unit,
    onSpeak: () -> Unit,
    onSpeakOnce: () -> Unit,
    onGenerateOnly: () -> Unit,
    onStop: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    /** 入力欄を置き換える前の確認中の文章（クリップボードや下書き）。null なら確認ダイアログを出さない */
    var pendingClip by remember { mutableStateOf<String?>(null) }
    var showScript by remember { mutableStateOf(false) }
    val scriptProgress by ScriptService.progress.collectAsState()
    val drafts by remember { ScriptStore.get(context) }.drafts.collectAsState()
    /** 再生中（一時停止中を含む）のエピソード。何も鳴っていなければ「止める」は押せない */
    val playing by SpeakService.playingEpisodeId.collectAsState()
    val speakingText by SpeakService.speakingText.collectAsState()
    val settings = remember { Settings(context) }
    /** 「読み上げる」でエピソードを作るか。切ればその場で読むだけで、一覧には残らない */
    var keepEpisode by remember { mutableStateOf(settings.keepEpisode) }
    /** 「すべて削除」の確認中の下書き。押した時点で見えていたものだけを消す */
    var confirmDeleteDrafts by remember { mutableStateOf<List<String>?>(null) }
    confirmDeleteDrafts?.let { ids ->
        AlertDialog(
            onDismissRequest = { confirmDeleteDrafts = null },
            title = { Text("下書きをすべて削除しますか？") },
            text = { Text("${ids.size} 件の下書きを削除します。エピソードは消えません。") },
            confirmButton = {
                TextButton(
                    onClick = { ScriptStore.get(context).deleteDrafts(ids); confirmDeleteDrafts = null },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("削除") }
            },
            dismissButton = { TextButton(onClick = { confirmDeleteDrafts = null }) { Text("やめる") } },
        )
    }

    if (showScript) {
        ScriptDialog(material = text, onDismiss = { showScript = false })
    }

    pendingClip?.let { clip ->
        AlertDialog(
            onDismissRequest = { pendingClip = null },
            title = { Text("入力欄を置き換えますか？") },
            text = {
                Text(
                    "今の文章は消えて、次の文章になります。\n\n" +
                        clip.take(CLIP_PREVIEW_MAX) + if (clip.length > CLIP_PREVIEW_MAX) "…" else ""
                )
            },
            confirmButton = {
                TextButton(onClick = { onTextChange(clip); pendingClip = null }) { Text("置き換える") }
            },
            dismissButton = {
                TextButton(onClick = { pendingClip = null }) { Text("やめる") }
            },
        )
    }
    Column(
        modifier = Modifier
            .padding(16.dp)
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth()) {
            FilledTonalButton(
                onClick = {
                    when {
                        settings.owuiKey.isBlank() ||
                            (settings.owuiModelMonologue.isBlank() && settings.owuiModelDialogue.isBlank()) ->
                            Toast.makeText(
                                context,
                                "設定で OpenWebUI の API キーとモデルを入れてください",
                                Toast.LENGTH_LONG,
                            ).show()
                        text.isBlank() ->
                            Toast.makeText(context, "入力欄に題材を入れてください", Toast.LENGTH_SHORT).show()
                        scriptProgress != null ->
                            Toast.makeText(context, "いま作成中の台本が終わってから頼んでください", Toast.LENGTH_SHORT).show()
                        else -> showScript = true
                    }
                },
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                modifier = Modifier.height(36.dp),
            ) { Text("台本を作る", style = MaterialTheme.typography.labelLarge) }
            Spacer(Modifier.weight(1f))
            FilledTonalButton(
                onClick = {
                    val clip = clipboard.getText()?.text
                    when {
                        clip.isNullOrBlank() ->
                            Toast.makeText(context, "クリップボードに文章がありません", Toast.LENGTH_SHORT).show()
                        // 入力欄が空なら消えるものがないので、確認せずに入れる
                        text.isBlank() -> onTextChange(clip)
                        else -> pendingClip = clip
                    }
                },
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                modifier = Modifier.height(36.dp),
            ) { Text("クリップボードで置き換え", style = MaterialTheme.typography.labelLarge) }
        }

        OutlinedTextField(
            value = text,
            onValueChange = onTextChange,
            label = { Text("読み上げる文章") },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 160.dp, max = 360.dp),
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            VoiceChips(
                voices = voices,
                selected = voice,
                onSelect = onVoiceSelect,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Filled.Settings, contentDescription = "設定")
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(
                    value = keepEpisode,
                    role = Role.Switch,
                    onValueChange = { keepEpisode = it; settings.keepEpisode = it },
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("エピソードに残す", style = MaterialTheme.typography.bodyLarge)
                Text(
                    if (keepEpisode) "読み上げた文章は、エピソードの一覧に残ります"
                    else "その場で読むだけで、一覧には残しません",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(checked = keepEpisode, onCheckedChange = null)
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = if (keepEpisode) onSpeak else onSpeakOnce, enabled = text.isNotBlank()) { Text("読み上げる") }
            if (keepEpisode) {
                OutlinedButton(onClick = onGenerateOnly, enabled = text.isNotBlank()) { Text("作るだけ") }
            }
            OutlinedButton(onClick = onStop, enabled = playing != null || speakingText) { Text("止める") }
            Spacer(modifier = Modifier.weight(1f))
            IconButton(onClick = onOpenSchedules) {
                Icon(YomiIcons.Schedule, contentDescription = "定時に作る")
            }
        }

        scriptProgress?.let { p ->
            ScriptProgressCard(p, onCancel = { ScriptService.cancel(context) })
        }
        if (drafts.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("台本の下書き", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                TextButton(onClick = { confirmDeleteDrafts = drafts.map { it.id } }) { Text("すべて削除") }
            }
            drafts.forEach { draft ->
                DraftCard(
                    draft = draft,
                    onUse = {
                        if (text.isBlank()) onTextChange(draft.script) else pendingClip = draft.script
                    },
                    onDelete = { ScriptStore.get(context).deleteDraft(draft.id) },
                )
            }
        }

    }
}

/** 設定のページ。読み上げタブの歯車から開く */
@Composable
private fun SettingsScreen(
    settings: Settings,
    voices: List<String>,
    server: String,
    onServerChange: (String) -> Unit,
    model: String,
    onModelChange: (String) -> Unit,
    onSave: () -> Unit,
    onClearCache: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    Column(modifier = Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← 戻る") }
            Text("設定", style = MaterialTheme.typography.titleMedium)
        }
        Column(
            modifier = Modifier
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("読み上げ（speech-proxy）", style = MaterialTheme.typography.titleSmall)
            OutlinedTextField(
                value = server,
                onValueChange = onServerChange,
                label = { Text("サーバー") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = model,
                onValueChange = onModelChange,
                label = { Text("モデル（空欄ならサーバーの既定）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onSave) { Text("保存") }
                OutlinedButton(onClick = onClearCache) { Text("キャッシュを削除") }
            }
            OutlinedButton(onClick = { DictActivity.open(context) }) { Text("読み辞書を編集") }
            ScriptSettings(settings, voices)
        }
    }
}

/** 台本の生成（OpenWebUI）と掛け合いの声の設定。ほかの設定とは別に保存する */
@Composable
private fun ScriptSettings(settings: Settings, voices: List<String>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var url by rememberSaveable { mutableStateOf(settings.owuiUrl) }
    var key by rememberSaveable { mutableStateOf(settings.owuiKey) }
    var modelMono by rememberSaveable { mutableStateOf(settings.owuiModelMonologue) }
    var modelDialogue by rememberSaveable { mutableStateOf(settings.owuiModelDialogue) }
    /** モデルの一覧から選んだものを入れる先 */
    var pickingFor by remember { mutableStateOf<Script.Mode?>(null) }
    var voiceA by rememberSaveable { mutableStateOf(settings.voiceA) }
    var voiceB by rememberSaveable { mutableStateOf(settings.voiceB) }
    var filterIds by rememberSaveable { mutableStateOf(settings.owuiFilterIds.joinToString(", ")) }
    var deleteChats by rememberSaveable { mutableStateOf(settings.owuiDeleteChats) }
    var autoEpisode by rememberSaveable { mutableStateOf(settings.scriptAutoEpisode) }
    var models by remember { mutableStateOf<List<OpenWebUiClient.Model>?>(null) }
    var loadingModels by remember { mutableStateOf(false) }

    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
    Text("台本の生成（OpenWebUI）", style = MaterialTheme.typography.titleSmall)
    OutlinedTextField(
        value = url,
        onValueChange = { url = it },
        label = { Text("OpenWebUI の URL") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = key,
        onValueChange = { key = it },
        label = { Text("API キー") },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth(),
    )
    Text(
        "プロンプトは OpenWebUI 側のカスタムモデルに設定してください（docs/openwebui-script-models.md）。",
        style = MaterialTheme.typography.bodySmall,
    )
    for ((mode, value) in listOf(Script.Mode.Monologue to modelMono, Script.Mode.Dialogue to modelDialogue)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = value,
                onValueChange = { if (mode == Script.Mode.Dialogue) modelDialogue = it else modelMono = it },
                label = { Text("${mode.label}用のモデル") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(
                onClick = {
                    loadingModels = true
                    scope.launch {
                        try {
                            models = OpenWebUiClient(url, key).models()
                            pickingFor = mode
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Toast.makeText(context, "モデルの一覧を取れませんでした: ${e.message}", Toast.LENGTH_LONG).show()
                        }
                        loadingModels = false
                    }
                },
                enabled = !loadingModels && key.isNotBlank(),
            ) { Text("一覧から") }
        }
    }
    OutlinedTextField(
        value = filterIds,
        onValueChange = { filterIds = it },
        label = { Text("一緒に有効にするフィルター ID（カンマ区切り）") },
        placeholder = { Text("例: thinking_sampling_presets") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = deleteChats, onCheckedChange = { deleteChats = it })
        Text("台本ができたら OpenWebUI のチャットを消す", style = MaterialTheme.typography.bodyMedium)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = autoEpisode, onCheckedChange = { autoEpisode = it })
        Text("台本ができたら、そのままエピソードにして音声まで作る", style = MaterialTheme.typography.bodyMedium)
    }
    Text("掛け合いの声", style = MaterialTheme.typography.titleSmall)
    Text("A（案内役）", style = MaterialTheme.typography.bodySmall)
    VoiceChips(voices = voices, selected = voiceA, onSelect = { voiceA = it })
    Text("B（聞き手）", style = MaterialTheme.typography.bodySmall)
    VoiceChips(voices = voices, selected = voiceB, onSelect = { voiceB = it })
    Button(onClick = {
        settings.owuiUrl = url
        settings.owuiKey = key
        settings.owuiModelMonologue = modelMono
        settings.owuiModelDialogue = modelDialogue
        settings.voiceA = voiceA
        settings.voiceB = voiceB
        settings.owuiFilterIds = filterIds.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        settings.owuiDeleteChats = deleteChats
        settings.scriptAutoEpisode = autoEpisode
        Toast.makeText(context, "保存しました", Toast.LENGTH_SHORT).show()
    }) { Text("台本の設定を保存") }

    models?.let { list ->
        AlertDialog(
            onDismissRequest = { models = null },
            title = { Text("${pickingFor?.label ?: ""}用のモデルを選ぶ") },
            text = {
                LazyColumn(modifier = Modifier.heightIn(max = 400.dp)) {
                    items(list) { m ->
                        Text(
                            if (m.name == m.id) m.id else "${m.name}（${m.id}）",
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (pickingFor == Script.Mode.Dialogue) modelDialogue = m.id else modelMono = m.id
                                    models = null
                                }
                                .padding(vertical = 12.dp),
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { models = null }) { Text("閉じる") } },
        )
    }
}

@Composable
private fun ScriptProgressCard(p: ScriptService.Progress, onCancel: () -> Unit) {
    // 進み具合は文字数が増えたときにしか届かない（調べている間は変わらない）ので、経過時間は自分で 1 秒ごとに進める
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = System.currentTimeMillis()
        }
    }
    val elapsed = (now - p.startedAt).coerceAtLeast(0) / 1000
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("台本を作成中（${p.mode.label}）", style = MaterialTheme.typography.bodyLarge)
            Text(
                "%d:%02d 経過".format(elapsed / 60, elapsed % 60) +
                    if (p.chars > 0) "・本文 ${p.chars} 文字" else "・調べています",
                style = MaterialTheme.typography.bodySmall,
            )
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            TextButton(onClick = onCancel) { Text("キャンセル") }
        }
    }
}

@Composable
private fun DraftCard(draft: ScriptStore.Draft, onUse: () -> Unit, onDelete: () -> Unit) {
    var confirmDelete by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(draft.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "${DateFormat.format("M/d HH:mm", draft.createdAt)} · ${draft.mode.label} · ${draft.script.length} 文字" +
                    (if (draft.sources > 0) " · 出典 ${draft.sources} 件" else "") +
                    (if (draft.elapsedMs > 0) " · 作成 ${formatElapsed(draft.elapsedMs)}" else ""),
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onUse) { Text("入力欄に入れる") }
                TextButton(onClick = { confirmDelete = true }) { Text("削除") }
            }
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("下書きを削除しますか？") },
            text = { Text(draft.title) },
            confirmButton = { TextButton(onClick = { confirmDelete = false; onDelete() }) { Text("削除") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("やめる") } },
        )
    }
}
