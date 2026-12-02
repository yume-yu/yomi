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
                    val out = File(dir, "$i.m4a")
                    Aac.encode(listOf(f), out)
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
