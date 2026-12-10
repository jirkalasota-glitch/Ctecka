package cz.jirka.ctecka

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder

/**
 * Vygenerovane vety ulozene jako AAC (24 kHz mono, 32 kb/s = cca 14 MB na hodinu poslechu).
 * Jedna veta = jeden soubor; slozka podle knihy a hlasu (zmena vzorku = nova slozka).
 */
class AudioCache(root: File, val bookId: String, voiceKey: String) {
    val bookDir = File(root, bookId)
    val dir = File(bookDir, voiceKey).apply { mkdirs() }

    private fun file(i: Int) = File(dir, "%05d.aac".format(i))

    fun has(i: Int) = file(i).exists()

    /** odhad delky z velikosti souboru (32 kb/s) */
    fun seconds(i: Int): Double = file(i).length() / 4000.0

    fun put(i: Int, pcm: FloatArray) {
        val tmp = File(dir, "%05d.tmp".format(i))
        Aac.encode(pcm, tmp)
        tmp.renameTo(file(i))
    }

    fun get(i: Int): FloatArray = Aac.decode(file(i))

    fun countDone(total: Int): Int = (0 until total).count { has(it) }

    companion object {
        fun root(filesDir: File) = File(filesDir, "audio")

        fun bookSizeBytes(filesDir: File, bookId: String): Long =
            File(root(filesDir), bookId).walkTopDown().filter { it.isFile }.sumOf { it.length() }

        fun deleteBook(filesDir: File, bookId: String) {
            File(root(filesDir), bookId).deleteRecursively()
        }
    }
}

object Aac {
    private const val SR = 24000
    private const val BITRATE = 32000
    private const val FREQ_INDEX = 6 // 24 kHz v ADTS tabulce

    fun encode(pcm: FloatArray, out: File) {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SR, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val info = MediaCodec.BufferInfo()
        var pos = 0
        var inDone = false
        var ptsUs = 0L
        FileOutputStream(out).use { fos ->
            val header = ByteArray(7)
            var frame = ByteArray(2048)
            while (true) {
                if (!inDone) {
                    val ii = codec.dequeueInputBuffer(10000)
                    if (ii >= 0) {
                        val buf = codec.getInputBuffer(ii)!!.order(ByteOrder.LITTLE_ENDIAN)
                        buf.clear()
                        val n = minOf((buf.capacity() / 2), pcm.size - pos, 4096)
                        if (n <= 0) {
                            codec.queueInputBuffer(ii, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            val sb = buf.asShortBuffer()
                            for (k in 0 until n) {
                                val v = (pcm[pos + k] * 32767f).coerceIn(-32768f, 32767f)
                                sb.put(v.toInt().toShort())
                            }
                            codec.queueInputBuffer(ii, 0, n * 2, ptsUs, 0)
                            pos += n
                            ptsUs += n * 1_000_000L / SR
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10000)
                if (oi >= 0) {
                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!isConfig && info.size > 0) {
                        val ob = codec.getOutputBuffer(oi)!!
                        ob.position(info.offset); ob.limit(info.offset + info.size)
                        if (frame.size < info.size) frame = ByteArray(info.size)
                        ob.get(frame, 0, info.size)
                        adts(header, info.size)
                        fos.write(header); fos.write(frame, 0, info.size)
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        }
        codec.stop(); codec.release()
    }

    private fun adts(h: ByteArray, payload: Int) {
        val len = payload + 7
        h[0] = 0xFF.toByte()
        h[1] = 0xF1.toByte()
        h[2] = ((1 shl 6) or (FREQ_INDEX shl 2) or (1 shr 2)).toByte()   // AAC LC, 24 kHz, mono
        h[3] = (((1 and 3) shl 6) or (len shr 11)).toByte()
        h[4] = ((len shr 3) and 0xFF).toByte()
        h[5] = (((len and 7) shl 5) or 0x1F).toByte()
        h[6] = 0xFC.toByte()
    }

    fun decode(f: File): FloatArray {
        val ex = MediaExtractor()
        ex.setDataSource(f.absolutePath)
        ex.selectTrack(0)
        val fmt = ex.getTrackFormat(0)
        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(fmt, null, null, 0)
        codec.start()
        val info = MediaCodec.BufferInfo()
        var out = FloatArray(SR * 10)
        var n = 0
        var inDone = false
        var ch = 1
        var pcmFloat = false
        try {
            while (true) {
                if (!inDone) {
                    val ii = codec.dequeueInputBuffer(10000)
                    if (ii >= 0) {
                        val buf = codec.getInputBuffer(ii)!!
                        val sz = ex.readSampleData(buf, 0)
                        if (sz < 0) {
                            codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true
                        } else {
                            codec.queueInputBuffer(ii, 0, sz, ex.sampleTime, 0); ex.advance()
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10000)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = codec.outputFormat
                    ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    pcmFloat = of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                } else if (oi >= 0) {
                    val ob = codec.getOutputBuffer(oi)!!.order(ByteOrder.LITTLE_ENDIAN)
                    ob.position(info.offset); ob.limit(info.offset + info.size)
                    if (pcmFloat) {
                        val fb = ob.asFloatBuffer()
                        val frames = fb.remaining() / ch
                        if (n + frames > out.size) out = out.copyOf(maxOf(out.size * 2, n + frames))
                        for (k in 0 until frames) { var s = 0f; repeat(ch) { s += fb.get() }; out[n++] = s / ch }
                    } else {
                        val sb = ob.asShortBuffer()
                        val frames = sb.remaining() / ch
                        if (n + frames > out.size) out = out.copyOf(maxOf(out.size * 2, n + frames))
                        for (k in 0 until frames) { var s = 0f; repeat(ch) { s += sb.get() / 32768f }; out[n++] = s / ch }
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } finally {
            codec.stop(); codec.release(); ex.release()
        }
        return out.copyOf(n)
    }
}
