package com.yumeyu.yomi

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/**
 * 段落ごとの Ogg Opus を、1 本の AAC（M4A）にする。
 *
 * Android にも iOS・macOS にも標準のエンコーダがあり、どこでも再生できるので、
 * 他の端末や Yomi 同士で受け渡すときに使う。Opus を一度 PCM に戻してから AAC-LC にエンコードし直す
 * （非可逆の圧縮を 2 回通るので、わずかに音質は落ちる）。
 */
object Aac {
    const val MIME = "audio/mp4a-latm"
    /** 声なら 48kbps の AAC-LC で十分（1 分で約 360KB） */
    private const val BIT_RATE = 48_000
    /**
     * 出力を待つ時間。バッファ 1 つは 20ms ほどの音声なので、毎回 10ms も待つと実時間なみに遅くなる。
     * 待つのは、次に進めない（入力も出力も空きがない）ときだけにする
     */
    private const val WAIT_US = 1_000L
    private const val FINAL_WAIT_US = 10_000L
    /** エンコーダに一度に渡す PCM の量（48kHz モノラルで約 0.7 秒） */
    private const val FLUSH_BYTES = 64 * 1024

    /** 同時にデコードする段落の数。1 パケットごとのやりとりが重いので、段落を並べてデコードして稼ぐ */
    private const val PARALLEL = 4

    /**
     * [inputs] を順につないで [output] に M4A として書く。[onProgress] には、書き終えた段落の数を渡す
     */
    suspend fun encode(inputs: List<File>, output: File, onProgress: (Int) -> Unit = {}) {
        if (inputs.isEmpty()) throw IOException("音声がありません")
        val encoder = PcmToAac(output)
        val started = System.nanoTime()
        try {
            coroutineScope {
                // 先の段落をいくつか並行してデコードしておき、エンコードは順番どおりに進める
                val decoded = inputs.map { file -> async(Dispatchers.IO, start = CoroutineStart.LAZY) { decode(file) } }
                decoded.take(PARALLEL).forEach { it.start() }
                decoded.forEachIndexed { i, d ->
                    decoded.getOrNull(i + PARALLEL)?.start()
                    val (format, pcm) = d.await()
                    encoder.setInputFormat(format)
                    encoder.write(pcm)
                    onProgress(i + 1)
                }
            }
            encoder.finish()
            Log.i("Yomi", "aac: ${inputs.size} files in ${(System.nanoTime() - started) / 1_000_000}ms")
        } finally {
            encoder.release()
        }
    }

    /** 1 つの Ogg Opus を PCM（16bit）に戻す。デコーダの出力の形式と一緒に返す */
    private suspend fun decode(file: File): Pair<MediaFormat, ByteArray> {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(file.path)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException("音声のトラックがありません: ${file.name}")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            decoder = codec
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            val pcm = ByteArrayOutputStream()
            var outFormat: MediaFormat? = null
            /** 出てきた PCM を渡す。終わりまで来たら true */
            fun handle(outIndex: Int): Boolean {
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> outFormat = codec.outputFormat
                    outIndex >= 0 -> {
                        if (info.size > 0) {
                            val buf = codec.getOutputBuffer(outIndex)!!
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val bytes = ByteArray(info.size)
                            buf.get(bytes)
                            pcm.write(bytes)
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        return info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    }
                }
                return false
            }
            while (true) {
                currentCoroutineContext().ensureActive()
                var progressed = false
                // 空いている入力をまとめて埋め、出ている出力をまとめて受け取る。1 つずつ待つと遅い
                while (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(0)
                    if (inIndex < 0) break
                    val buf = codec.getInputBuffer(inIndex)!!
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                    progressed = true
                }
                while (true) {
                    val outIndex = codec.dequeueOutputBuffer(info, 0)
                    if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    progressed = true
                    if (handle(outIndex)) return finished(outFormat ?: codec.outputFormat, pcm)
                }
                // どちらも進まなければ、出力が出るまで少し待つ
                if (!progressed && handle(codec.dequeueOutputBuffer(info, if (inputDone) FINAL_WAIT_US else WAIT_US))) {
                    return finished(outFormat ?: codec.outputFormat, pcm)
                }
            }
        } finally {
            decoder?.let { runCatching { it.stop() }; it.release() }
            extractor.release()
        }
    }

    private fun finished(format: MediaFormat, pcm: ByteArrayOutputStream) = format to pcm.toByteArray()

    /** PCM（16bit）を受け取って AAC にエンコードし、M4A に書き出す */
    private class PcmToAac(output: File) {
        private val muxer = MediaMuxer(output.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        private var encoder: MediaCodec? = null
        private var sampleRate = 0
        private var channels = 0
        private var track = -1
        private var muxerStarted = false
        /** これまでに渡したサンプル数（1 チャンネルあたり）。時刻の計算に使う */
        private var samples = 0L
        private val info = MediaCodec.BufferInfo()

        /** デコーダの出力の形式。最初の段落で決めた形式と違えば、つなげないので止める */
        fun setInputFormat(format: MediaFormat) {
            val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val ch = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            if (format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                format.getInteger(MediaFormat.KEY_PCM_ENCODING) != android.media.AudioFormat.ENCODING_PCM_16BIT
            ) throw IOException("16bit 以外の PCM には対応していません")
            if (encoder != null) {
                if (rate != sampleRate || ch != channels) {
                    throw IOException("段落ごとに音声の形式が違います（${sampleRate}Hz/${channels}ch と ${rate}Hz/${ch}ch）")
                }
                return
            }
            sampleRate = rate
            channels = ch
            val f = MediaFormat.createAudioFormat(MIME, rate, ch).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            }
            encoder = MediaCodec.createEncoderByType(MIME).also {
                it.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                it.start()
            }
        }

        /** まだエンコーダに渡していない PCM。小さいまま渡すと 1 回ごとのやりとりが重いので、ためてから渡す */
        private val pending = ByteArrayOutputStream()

        fun write(pcm: ByteArray) {
            if (encoder == null) throw IOException("音声の形式が分かる前にデータが来ました")
            pending.write(pcm)
            if (pending.size() >= FLUSH_BYTES) flush()
        }

        private fun flush() {
            val codec = encoder ?: return
            val pcm = pending.toByteArray()
            pending.reset()
            var offset = 0
            while (offset < pcm.size) {
                val inIndex = codec.dequeueInputBuffer(0)
                if (inIndex < 0) {
                    // 入力に空きがない。出力を引き取って空くのを待つ
                    drain(waitUs = WAIT_US)
                    continue
                }
                val buf = codec.getInputBuffer(inIndex)!!
                buf.clear()
                // フレームの途中で切らないよう、チャンネル数×2 バイトの倍数にそろえる
                val frame = 2 * channels
                val n = minOf(buf.remaining(), pcm.size - offset) / frame * frame
                buf.put(pcm, offset, n)
                codec.queueInputBuffer(inIndex, 0, n, presentationUs(), 0)
                samples += n / frame
                offset += n
                drain(waitUs = 0)
            }
        }

        fun finish() {
            val codec = encoder ?: throw IOException("音声がありません")
            flush()
            while (true) {
                val inIndex = codec.dequeueInputBuffer(FINAL_WAIT_US)
                if (inIndex >= 0) {
                    codec.queueInputBuffer(inIndex, 0, 0, presentationUs(), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    break
                }
                drain(waitUs = 0)
            }
            drain(waitUs = FINAL_WAIT_US, untilEnd = true)
            if (muxerStarted) muxer.stop()
        }

        fun release() {
            encoder?.let { runCatching { it.stop() }; it.release() }
            runCatching { muxer.release() }
        }

        private fun presentationUs() = samples * 1_000_000L / sampleRate

        /** エンコーダの出力を、出ているぶんだけ（終わりなら最後まで）書き出す */
        private fun drain(waitUs: Long, untilEnd: Boolean = false) {
            val codec = encoder ?: return
            while (true) {
                val outIndex = codec.dequeueOutputBuffer(info, waitUs)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!untilEnd) return
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    outIndex >= 0 -> {
                        val buf = codec.getOutputBuffer(outIndex)!!
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (info.size > 0 && !isConfig && muxerStarted) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            muxer.writeSampleData(track, buf, info)
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                }
            }
        }
    }
}
