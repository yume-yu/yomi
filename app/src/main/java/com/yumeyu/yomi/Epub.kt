package com.yumeyu.yomi

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * エピソードを EPUB 3 のメディアオーバーレイ（文章＋音声＋段落ごとの時刻）にする。
 * Yomi 同士の受け渡し（Android・iOS・macOS）に使う。Apple Books などでも、文章を追いながら聞ける。
 *
 * 中身:
 * - `OEBPS/script.xhtml`: 台本。段落ごとに `<p id="c0">`。掛け合いなら声の名前も付ける
 * - `OEBPS/script.smil`: 段落と音声の対応（段落ごとに 1 ファイル、clipBegin〜clipEnd）
 * - `OEBPS/audio/0000.opus` など: 段落ごとの音声。Opus はそのまま、AAC は段落ごとに変換する
 * - `OEBPS/yomi/episode.json`: Yomi で読み込むための情報（元の文章、声、モデルなど）。
 *   ほかのアプリはこれを無視する
 */
object Epub {
    enum class Audio(val extension: String, val mediaType: String) {
        /** EPUB 3.3 のコアメディアタイプ（Ogg に入った Opus） */
        Opus("opus", "audio/opus"),
        Aac("m4a", "audio/mp4"),
    }

    /** 同時に変換する段落の数 */
    private const val PARALLEL = 4

    suspend fun write(
        context: Context,
        episode: Episode,
        chunkFiles: List<File>,
        audio: Audio,
        output: File,
        onProgress: (done: Int, total: Int) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val workDir = File(context.cacheDir, "epub-${episode.id}").apply { deleteRecursively(); mkdirs() }
        try {
            // 段落ごとの音声と長さ
            val (audioFiles, durations) = when (audio) {
                Audio.Opus -> chunkFiles to episode.durationsMs
                Audio.Aac -> encodeChunks(chunkFiles, workDir, onProgress)
            }
            ZipOutputStream(output.outputStream().buffered()).use { zip ->
                // mimetype は先頭に、圧縮せずに置く決まり
                zip.putStored("mimetype", "application/epub+zip".toByteArray())
                zip.putText("META-INF/container.xml", CONTAINER)
                zip.putText("OEBPS/package.opf", packageOpf(episode, audio, durations))
                zip.putText("OEBPS/nav.xhtml", navXhtml(episode))
                zip.putText("OEBPS/style.css", STYLE)
                zip.putText("OEBPS/script.xhtml", scriptXhtml(episode))
                zip.putText("OEBPS/script.smil", scriptSmil(episode, audio, durations))
                zip.putText("OEBPS/yomi/episode.json", yomiJson(episode, audio, durations).toString(2))
                audioFiles.forEachIndexed { i, f ->
                    zip.putNextEntry(ZipEntry("OEBPS/" + audioPath(i, audio)))
                    f.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    /** 段落ごとに AAC にする。長さは変換したファイルから測り直す（エンコーダの頭の分だけ少し延びる） */
    private suspend fun encodeChunks(
        files: List<File>,
        dir: File,
        onProgress: (done: Int, total: Int) -> Unit,
    ): Pair<List<File>, List<Long>> = coroutineScope {
        val done = AtomicInteger()
        val limit = Semaphore(PARALLEL)
        val results = files.mapIndexed { i, f ->
            async {
                limit.withPermit {
                    // 読み込んだ AAC の段落は、そのまま使う
                    val out = if (f.extension == "m4a") f else File(dir, "$i.m4a").also { Aac.encode(listOf(f), it) }
                    onProgress(done.incrementAndGet(), files.size)
                    out to GenerateService.probeDurationMs(out)
                }
            }
        }.awaitAll()
        results.map { it.first } to results.map { it.second }
    }

    private fun audioPath(index: Int, audio: Audio) = "audio/%04d.%s".format(index, audio.extension)

    /** 声の名前を出すのは掛け合いのときだけ */
    private fun speakerOf(episode: Episode, index: Int): String? =
        if (episode.isDialogue) episode.voiceOf(index) else null

    private fun packageOpf(episode: Episode, audio: Audio, durations: List<Long>): String {
        val audioItems = episode.chunks.indices.joinToString("\n") { i ->
            """    <item id="a$i" href="${audioPath(i, audio)}" media-type="${audio.mediaType}"/>"""
        }
        return """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid" xml:lang="ja">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">urn:uuid:${episode.id}</dc:identifier>
    <dc:title>${esc(episode.title)}</dc:title>
    <dc:language>ja</dc:language>
    <dc:creator>Yomi</dc:creator>
    <dc:date>${iso(episode.createdAt)}</dc:date>
    <meta property="dcterms:modified">${iso(System.currentTimeMillis())}</meta>
    <meta property="media:narrator">${esc(episode.voicesLabel)}</meta>
    <meta property="media:duration" refines="#overlay">${clock(durations.sum())}</meta>
    <meta property="media:duration">${clock(durations.sum())}</meta>
    <meta property="media:active-class">-epub-media-overlay-active</meta>
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item id="script" href="script.xhtml" media-type="application/xhtml+xml" media-overlay="overlay"/>
    <item id="overlay" href="script.smil" media-type="application/smil+xml"/>
    <item id="css" href="style.css" media-type="text/css"/>
    <item id="yomi" href="yomi/episode.json" media-type="application/json"/>
$audioItems
  </manifest>
  <spine>
    <itemref idref="script"/>
  </spine>
</package>
"""
    }

    private fun navXhtml(episode: Episode) = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="ja" lang="ja">
<head><meta charset="UTF-8"/><title>${esc(episode.title)}</title></head>
<body>
  <nav epub:type="toc"><ol><li><a href="script.xhtml">${esc(episode.title)}</a></li></ol></nav>
</body>
</html>
"""

    private fun scriptXhtml(episode: Episode): String {
        val paragraphs = episode.chunks.indices.joinToString("\n") { i ->
            val speaker = speakerOf(episode, i)
            val label = speaker?.let { """<span class="speaker">${esc(it)}</span>""" }.orEmpty()
            val voice = esc(episode.voiceOf(i))
            """  <p id="c$i" class="line" data-voice="$voice">$label${esc(episode.chunks[i])}</p>"""
        }
        return """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="ja" lang="ja">
<head>
  <meta charset="UTF-8"/>
  <title>${esc(episode.title)}</title>
  <link rel="stylesheet" type="text/css" href="style.css"/>
</head>
<body>
<section epub:type="bodymatter chapter">
  <h1>${esc(episode.title)}</h1>
$paragraphs
</section>
</body>
</html>
"""
    }

    private fun scriptSmil(episode: Episode, audio: Audio, durations: List<Long>): String {
        val pars = episode.chunks.indices.joinToString("\n") { i ->
            """    <par id="p$i"><text src="script.xhtml#c$i"/><audio src="${audioPath(i, audio)}" clipBegin="0s" clipEnd="${seconds(durations.getOrElse(i) { 0 })}"/></par>"""
        }
        return """<?xml version="1.0" encoding="UTF-8"?>
<smil xmlns="http://www.w3.org/ns/SMIL" xmlns:epub="http://www.idpf.org/2007/ops" version="3.0">
  <body>
  <seq id="seq" epub:textref="script.xhtml" epub:type="bodymatter chapter">
$pars
  </seq>
  </body>
</smil>
"""
    }

    /** Yomi で読み込み直すための情報。EPUB の本体（XHTML・SMIL）からも組み立てられるが、元の文章や声はここにしかない */
    private fun yomiJson(episode: Episode, audio: Audio, durations: List<Long>) = JSONObject()
        .put("format", "yomi-episode")
        .put("version", 1)
        .put("id", episode.id)
        .put("createdAt", episode.createdAt)
        .put("title", episode.title)
        .put("text", episode.text)
        .put("model", episode.model)
        .put("voice", episode.voice)
        .put("chunks", JSONArray(episode.chunks))
        .put("chunkVoices", JSONArray(episode.chunkVoices))
        .put("durationsMs", JSONArray(durations))
        .put("audio", JSONArray(episode.chunks.indices.map { audioPath(it, audio) }))
        .put("resumeIndex", episode.resumeIndex)
        .put("resumePositionMs", episode.resumePositionMs)

    /** 読み込んだ結果。[existing] なら、同じエピソードがすでにあったので取り込んでいない */
    data class Imported(val episode: Episode, val existing: Boolean)

    /**
     * Yomi で書き出した EPUB を読み込み、エピソードとして取り込む。
     * 元の文章や声は `yomi/episode.json` にしかないので、それが無い EPUB（ほかのアプリで作ったもの）は読めない
     */
    suspend fun import(context: Context, uri: android.net.Uri): Imported = withContext(Dispatchers.IO) {
        val temp = File(context.cacheDir, "import-${System.nanoTime()}.epub")
        try {
            context.contentResolver.openInputStream(uri)?.use { input -> temp.outputStream().use { input.copyTo(it) } }
                ?: throw java.io.IOException("ファイルを開けませんでした")
            java.util.zip.ZipFile(temp).use { zip -> importZip(context, zip) }
        } finally {
            temp.delete()
        }
    }

    private fun importZip(context: Context, zip: java.util.zip.ZipFile): Imported {
        fun text(name: String): String = zip.getEntry(name)?.let { e -> zip.getInputStream(e).use { it.readBytes().decodeToString() } }
            ?: throw java.io.IOException("EPUB の中に $name がありません")
        if (zip.getEntry("mimetype")?.let { text("mimetype").trim() } != "application/epub+zip") {
            throw java.io.IOException("EPUB ではありません")
        }
        // container.xml → package.opf の場所。Yomi の情報は package.opf と同じ階層の yomi/episode.json
        val opfPath = Regex("""full-path="([^"]+)"""").find(text("META-INF/container.xml"))?.groupValues?.get(1)
            ?: throw java.io.IOException("EPUB の目次が見つかりません")
        val base = opfPath.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
        val json = zip.getEntry(base + "yomi/episode.json")
            ?.let { JSONObject(text(base + "yomi/episode.json")) }
            ?: throw java.io.IOException("Yomi で書き出した EPUB ではありません（yomi/episode.json がありません）")
        if (json.optString("format") != "yomi-episode") throw java.io.IOException("Yomi のエピソードの形式ではありません")
        if (json.optInt("version") > 1) throw java.io.IOException("新しい版の Yomi で書き出されたので読めません。Yomi を更新してください")

        fun strings(key: String) = json.optJSONArray(key)?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty()
        fun longs(key: String) = json.optJSONArray(key)?.let { a -> List(a.length()) { a.getLong(it) } }.orEmpty()
        val chunks = strings("chunks")
        val audio = strings("audio")
        if (chunks.isEmpty() || audio.size != chunks.size) throw java.io.IOException("段落と音声の数が合いません")

        val id = json.getString("id")
        val store = EpisodeStore.get(context)
        store.get(id)?.let { return Imported(it, existing = true) }

        val durations = longs("durationsMs")
        val episode = Episode(
            id = id,
            createdAt = json.optLong("createdAt", System.currentTimeMillis()),
            text = json.optString("text").ifEmpty { chunks.joinToString("\n") },
            model = json.optString("model"),
            voice = json.optString("voice"),
            chunks = chunks,
            chunkVoices = strings("chunkVoices"),
            ready = chunks.size,
            durationsMs = durations,
            sizesBytes = audio.map { zip.getEntry(base + it)?.size ?: 0L },
            resumeIndex = json.optInt("resumeIndex").coerceIn(0, chunks.size - 1),
            resumePositionMs = json.optLong("resumePositionMs"),
        )
        val imported = store.import(episode) { dir ->
            audio.forEachIndexed { i, path ->
                val ext = when (path.substringAfterLast('.').lowercase()) {
                    "opus", "ogg" -> "ogg"
                    "m4a", "mp4", "aac" -> "m4a"
                    else -> throw java.io.IOException("対応していない音声の形式です: $path")
                }
                val entry = zip.getEntry(base + path) ?: throw java.io.IOException("音声がありません: $path")
                File(dir, "$i.$ext").outputStream().use { out -> zip.getInputStream(entry).use { it.copyTo(out) } }
            }
        }
        // 長さが書かれていなければ、ファイルから測る
        val fixed = if (durations.size == chunks.size) imported else store.update(id) { e ->
            e.copy(durationsMs = chunks.indices.map { GenerateService.probeDurationMs(store.chunkFile(id, it)) })
        } ?: imported
        return Imported(fixed, existing = false)
    }

    private const val CONTAINER = """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>
"""

    private const val STYLE = """body { line-height: 1.8; }
p.line { margin: 0 0 0.8em; }
.speaker { display: block; font-size: 0.75em; color: #888; }
.-epub-media-overlay-active { background-color: rgba(255, 220, 80, 0.35); }
"""

    private fun ZipOutputStream.putStored(name: String, bytes: ByteArray) {
        val crc = CRC32().apply { update(bytes) }
        putNextEntry(ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            compressedSize = bytes.size.toLong()
            this.crc = crc.value
        })
        write(bytes)
        closeEntry()
    }

    private fun ZipOutputStream.putText(name: String, text: String) {
        putNextEntry(ZipEntry(name))
        (this as OutputStream).write(text.toByteArray())
        closeEntry()
    }

    internal fun esc(s: String) = s
        // XML に書けない制御文字は落とす
        .replace(Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F]"), "")
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun iso(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(ms))

    /** SMIL の時刻（例: 4.418s） */
    internal fun seconds(ms: Long) = "%d.%03ds".format(ms / 1000, ms % 1000)

    /** media:duration の時刻（例: 0:11:50.123） */
    internal fun clock(ms: Long) =
        "%d:%02d:%02d.%03d".format(ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)
}
