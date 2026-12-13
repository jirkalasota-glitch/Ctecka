package cz.jirka.ctecka

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.PlaybackParams
import android.net.Uri
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import android.os.Process
import android.os.SystemClock
import kotlin.concurrent.thread

/** Kdo cte nahlas. Callbacky muzou prijit z libovolneho vlakna. */
interface Speaker {
    interface Callbacks {
        fun onSentence(i: Int)
        fun onDone()
        fun onError(msg: String)
        fun onStatus(msg: String?)
        fun onDiag(msg: String?) {}
        /** priprava cele knihy: hotovo vet / celkem, bezi? */
        fun onPrepare(done: Int, total: Int, running: Boolean) {}
    }

    fun start(sentences: List<String>, from: Int, rate: Float)
    fun stop()

    /** pauza se zachovanim zasoby; false = hlas to neumi (pak se vola stop) */
    fun pause(): Boolean = false

    /** pokracovani po pause(); false = neni co obnovit (pak se vola start) */
    fun resume(rate: Float): Boolean = false

    /** zacne generovat od vety [from], ale nehraje (priprava zasoby) */
    fun prepare(sentences: List<String>, from: Int, rate: Float) {}

    /** kniha, ke ktere patri ulozene audio */
    fun setBook(id: String) {}

    /** pripravit celou knihu predem (jen vlastni hlas) */
    fun prepareWholeBook(sentences: List<String>, from: Int, on: Boolean) {}
    fun setRate(rate: Float, sentences: List<String>, current: Int)
    fun release()
}

// ======================================================================
// Hlas telefonu (Google TTS apod.)
// ======================================================================
class SystemSpeaker(ctx: Context, private val cb: Speaker.Callbacks) : Speaker, TextToSpeech.OnInitListener {
    private val tts = TextToSpeech(ctx, this)
    private var ready = false
    private var pending: Triple<List<String>, Int, Float>? = null
    private var sentences: List<String> = emptyList()
    private var index = 0
    private var queuedUpTo = -1
    @Volatile private var generation = 0
    private var running = false

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            cb.onError("Hlas v telefonu se nepodařilo spustit. Zkontroluj Nastavení → Převod textu na řeč.")
            return
        }
        ready = true
        tts.setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        )
        val r = tts.setLanguage(Locale("cs", "CZ"))
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            cb.onError("Chybí český hlas. Otevři „Hlas“ → Nastavení hlasu telefonu a stáhni češtinu.")
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {
                val (g, i) = parse(id) ?: return
                if (g != generation) return
                synchronized(this@SystemSpeaker) { index = i; fill() }
                cb.onSentence(i)
            }

            override fun onDone(id: String) {
                val (g, i) = parse(id) ?: return
                if (g != generation) return
                if (i >= sentences.size - 1) { running = false; cb.onDone() }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(id: String) = onDone(id)
            override fun onError(id: String, errorCode: Int) = onDone(id)
        })
        pending?.let { (s, f, r2) -> pending = null; start(s, f, r2) }
    }

    private fun parse(id: String): Pair<Int, Int>? {
        val p = id.split(':')
        if (p.size != 2) return null
        return Pair(p[0].toIntOrNull() ?: return null, p[1].toIntOrNull() ?: return null)
    }

    @Synchronized
    override fun start(sentences: List<String>, from: Int, rate: Float) {
        if (!ready) { pending = Triple(sentences, from, rate); return }
        this.sentences = sentences
        generation++
        running = true
        tts.stop()
        tts.setSpeechRate(rate)
        index = from
        queuedUpTo = from - 1
        fill()
    }

    private fun fill() {
        if (!running) return
        while (queuedUpTo < index + 3 && queuedUpTo < sentences.size - 1) {
            val q = queuedUpTo + 1
            val mode = if (q == index && queuedUpTo == index - 1) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            tts.speak(sentences[q], mode, null, "$generation:$q")
            queuedUpTo = q
        }
    }

    @Synchronized
    override fun stop() {
        pending = null
        running = false
        generation++
        tts.stop()
    }

    override fun setRate(rate: Float, sentences: List<String>, current: Int) {
        if (running) start(sentences, current, rate) else tts.setSpeechRate(rate)
    }

    override fun release() {
        stop()
        tts.shutdown()
    }
}

// ======================================================================
// Vlastni hlas (Pocket TTS v telefonu)
// ======================================================================
class PocketSpeaker(private val ctx: Context, private val cb: Speaker.Callbacks) : Speaker {

    private var voice: PocketVoice? = null
    private var voiceKey: String? = null
    private val lock = Object()
    private val track: AudioTrack
    @Volatile private var rate = 1f

    // --- co se cte ---
    @Volatile private var sentences: List<String> = emptyList()
    @Volatile private var cache: AudioCache? = null
    @Volatile private var bookId: String? = null
    /** kde je prehravani (i v pauze) - od tud generator pripravuje dopredu */
    @Volatile private var playIndex = 0
    @Volatile private var wholeBook = false

    // --- generator (jedno vlakno po celou dobu) ---
    private val generators = ArrayList<Thread>()
    /** vety, ktere prave nekdo generuje (pri priprave knihy bezi 2 generatory soubezne) */
    private val inProgress = HashSet<Int>()
    /** (cas ms, kumulativne vygenerovane sekundy) za posledni minutu - skutecna rychlost */
    private val progressLog = ArrayDeque<Pair<Long, Double>>()
    @Volatile private var genAlive = false
    @Volatile private var genEpoch = 0          // zmena = zrusit rozdelanou vetu
    private val genSignal = Object()
    @Volatile private var genSec = 0.0
    @Volatile private var audioSec = 0.0
    @Volatile private var lastError: String? = null

    // --- prehravac ---
    @Volatile private var playGen = 0
    @Volatile private var paused = false
    private var player: Thread? = null

    init {
        val min = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(24000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build()
            )
            .setBufferSizeInBytes(maxOf(min, 24000 * 4 / 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    // ================= hlas + ulozene audio =================

    /** nacte model a vzorek hlasu (pomale, vola se z vlakna generatoru) */
    private fun ensureVoice(): PocketVoice {
        synchronized(lock) {
            voice?.let { return it }
            cb.onStatus("Připravuji hlas…")
            val v = PocketVoice(PocketVoice.modelDir(ctx.filesDir))
            val sample = voiceSampleFile(ctx)
            if (!sample.exists()) {
                v.close()
                throw IllegalStateException("Chybí vzorek hlasu – vyber ho v nabídce Hlas.")
            }
            v.setVoice(readFloats(sample))
            voice = v
            cb.onStatus(null)
            return v
        }
    }

    private fun currentVoiceKey(): String {
        voiceKey?.let { return it }
        val f = voiceSampleFile(ctx)
        val md = java.security.MessageDigest.getInstance("SHA-1")
        if (f.exists()) md.update(f.readBytes())
        md.update((PocketVoice.TAG + "|t0.5|s2").toByteArray())
        val k = md.digest().joinToString("") { "%02x".format(it) }.take(12)
        voiceKey = k
        return k
    }

    private fun ensureCache(): AudioCache? {
        val id = bookId ?: return null
        val c = cache
        if (c != null && c.bookId == id) return c
        val n = AudioCache(AudioCache.root(ctx.filesDir), id, currentVoiceKey())
        cache = n
        return n
    }

    override fun setBook(id: String) {
        if (id == bookId) return
        bookId = id
        cache = null
        wholeBook = false
        kick(cancel = true)
    }

    /** po zmene vzorku hlasu (stare audio patri ke staremu hlasu) */
    fun reloadVoice() {
        stopPlayer(2000)
        stopGenerator(5000)
        synchronized(lock) { voice?.close(); voice = null }
        voiceKey = null
        cache = null
    }

    // ================= generator =================

    private fun kick(cancel: Boolean) {
        if (cancel) genEpoch++
        synchronized(genSignal) { (genSignal as Object).notifyAll() }
    }

    private fun ensureGenerator() {
        synchronized(generators) {
            generators.removeAll { !it.isAlive }
            if (generators.isNotEmpty()) { kick(false); return }
            genAlive = true
            // 1. generator vzdy; 2. jen pri priprave cele knihy (vyuzije dalsi jadra)
            generators += thread(name = "hlas-generator-1") { genLoop(0) }
            generators += thread(name = "hlas-generator-2") { genLoop(1) }
        }
    }

    private fun stopGenerator(ms: Long) {
        genAlive = false
        genEpoch++
        kick(false)
        val list = synchronized(generators) { ArrayList(generators).also { generators.clear() } }
        for (t in list) try { t.join(ms) } catch (_: InterruptedException) {}
    }

    /** skutecna rychlost generovani (sekund zvuku za sekundu) za posledni minutu */
    private fun throughput(): Double = synchronized(progressLog) {
        if (progressLog.size < 2) return 0.0
        val a = progressLog.first(); val b = progressLog.last()
        val dt = (b.first - a.first) / 1000.0
        if (dt < 5) 0.0 else (b.second - a.second) / dt
    }

    private fun logProgress() = synchronized(progressLog) {
        val now = SystemClock.elapsedRealtime()
        progressLog.addLast(now to audioSec)
        while (progressLog.size > 2 && now - progressLog.first().first > 60_000) progressLog.removeFirst()
    }

    /** odhad zbyvajiciho casu pripravy (s), nebo -1 */
    fun prepEtaSeconds(): Long {
        val c = cache ?: return -1
        val sp = throughput()
        if (sp <= 0.05) return -1
        val s = sentences
        var letters = 0L
        for (i in s.indices) if (!c.has(i)) letters += s[i].length
        return ((letters / 11.0) / sp).toLong()   // cca 11 znaku za sekundu reci
    }

    /** odhad, kolik sekund je pripraveno od mista prehravani */
    private fun readyAhead(c: AudioCache): Double {
        var sec = 0.0
        var i = playIndex
        while (i < sentences.size && c.has(i) && sec < 600) { sec += c.seconds(i); i++ }
        return sec
    }

    private fun genLoop(worker: Int) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            var errorsInRow = 0
            var lastProgress = 0L
            while (genAlive) {
                // druhy generator pomaha jen pri priprave cele knihy
                if (worker > 0 && !wholeBook) { waitSignal(2000); continue }
                val c = ensureCache()
                val s = sentences
                if (c == null || s.isEmpty()) { waitSignal(1000); continue }

                // dalsi chybejici veta od mista prehravani, kterou zrovna nikdo nedela
                val i: Int
                synchronized(inProgress) {
                    var k = playIndex
                    while (k < s.size && (c.has(k) || k in inProgress)) k++
                    if (k >= s.size && wholeBook) {
                        // od mista prehravani je hotovo - zkontrolovat i zacatek knihy
                        var j = 0
                        while (j < s.size && (c.has(j) || j in inProgress)) j++
                        if (j < s.size) k = j
                    }
                    if (k < s.size) inProgress += k
                    i = k
                }
                if (i >= s.size) {
                    val nobodyWorking = synchronized(inProgress) { inProgress.isEmpty() }
                    if (wholeBook && nobodyWorking) { wholeBook = false; cb.onPrepare(s.size, s.size, false) }
                    waitSignal(3000); continue
                }
                try {
                // bez pripravy cele knihy staci ~60 s dopredu
                if (!wholeBook && i >= playIndex && readyAhead(c) > 60) { waitSignal(1000); continue }
                if (worker > 0 && !wholeBook) continue
                if (wholeBook && !batteryOk()) {
                    wholeBook = false
                    cb.onPrepare(c.countDone(s.size), s.size, false)
                    cb.onError("Příprava knihy zastavena – baterie je pod 15 %. Připoj nabíječku a spusť ji znovu.")
                    continue
                }

                val v = ensureVoice()
                val epoch = genEpoch
                val t0 = SystemClock.elapsedRealtime()
                val pcm = try {
                    synthChecked(v, s[i]) { epoch != genEpoch || !genAlive }
                } catch (e: Throwable) {
                    CrashLog.note(ctx, "Chyba při generování věty: \"${s[i]}\"", e)
                    if (++errorsInRow >= 3) throw e
                    FloatArray(24000 / 5) // vetu preskocit (kratke ticho)
                } ?: continue  // zruseno (posun / jina kniha)
                errorsInRow = 0
                // veta + kratka pauza za ni
                val withPause = pcm.copyOf(pcm.size + 24000 / 5)
                if (epoch != genEpoch || c !== cache) continue
                c.put(i, withPause)
                synchronized(progressLog) {
                    genSec += (SystemClock.elapsedRealtime() - t0) / 1000.0
                    audioSec += pcm.size / 24000.0
                }
                logProgress()
                val now = SystemClock.elapsedRealtime()
                if (worker == 0 && wholeBook && now - lastProgress > 3000) {
                    lastProgress = now
                    cb.onPrepare(c.countDone(s.size), s.size, true)
                }
                } finally {
                    synchronized(inProgress) { inProgress -= i }
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: Throwable) {
            CrashLog.note(ctx, "Vlastní hlas selhal", e)
            lastError = e.message
            cb.onStatus(null)
            wholeBook = false
            cb.onError("Vlastní hlas selhal: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * Vygeneruje vetu (po kusech do 150 znaku). Kdyz je vysledek podezrele kratky
     * (vynechana slova) nebo dlouhy (blabol), zkusi to znovu - az 2x.
     */
    private fun synthChecked(v: PocketVoice, text: String, cancelled: () -> Boolean): FloatArray? {
        val parts = ArrayList<FloatArray>()
        for (part in splitForVoice(text)) {
            val letters = part.count { it.isLetterOrDigit() }
            var best: FloatArray? = null
            var bestErr = Double.MAX_VALUE
            for (attempt in 0..2) {
                val a = v.synth(part, cancelled) ?: return null
                val sec = a.size / 24000.0
                // bezna rec: cca 9-16 pismen za sekundu
                val rate = if (sec > 0.05) letters / sec else 999.0
                // kratke vety maji za sebou prirozene ticho -> kontrolovat jen delsi
                val err = when {
                    letters >= 12 && rate > 19 -> rate / 19 - 1      // moc kratke = neco chybi
                    letters >= 25 && rate < 5.5 -> 5.5 / rate - 1   // moc dlouhe = blabol
                    else -> 0.0
                }
                if (err < bestErr) { best = a; bestErr = err }
                if (err == 0.0) break
            }
            parts += best!!
        }
        val n = parts.sumOf { it.size }
        val out = FloatArray(n)
        var p = 0
        for (a in parts) { System.arraycopy(a, 0, out, p, a.size); p += a.size }
        return out
    }

    private fun batteryOk(): Boolean {
        val i = ctx.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            ?: return true
        val level = i.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, 100)
        val scale = i.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
        val plugged = i.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0
        return plugged || level * 100 / maxOf(scale, 1) >= 15
    }

    private fun waitSignal(ms: Long) {
        synchronized(genSignal) { (genSignal as Object).wait(ms) }
    }

    override fun prepareWholeBook(sentences: List<String>, from: Int, on: Boolean) {
        this.sentences = sentences
        if (player?.isAlive != true) playIndex = from
        wholeBook = on
        if (on) {
            ensureGenerator()
            val c = ensureCache()
            cb.onPrepare(c?.countDone(sentences.size) ?: 0, sentences.size, true)
        } else {
            val c = cache
            cb.onPrepare(c?.countDone(sentences.size) ?: 0, sentences.size, false)
            kick(false)
        }
    }

    val preparingWholeBook get() = wholeBook

    // ================= prehravac =================

    override fun start(sentences: List<String>, from: Int, rate: Float) {
        stopPlayer(400)
        this.sentences = sentences
        this.rate = rate
        playIndex = from
        paused = false
        kick(cancel = true)
        ensureGenerator()
        val g = ++playGen

        player = thread(name = "hlas-prehravani") {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                applyRate()
                track.play()
                var written = 0L
                var i = from
                var lastDiag = 0L
                while (g == playGen && i < sentences.size) {
                    val c = ensureCache() ?: break
                    // cekani na vygenerovani vety
                    while (g == playGen && !c.has(i)) {
                        diag(c, waiting = true)
                        Thread.sleep(150)
                    }
                    if (g != playGen) break
                    val pcm = try { c.get(i) } catch (e: Throwable) {
                        CrashLog.note(ctx, "Poškozený zvukový soubor věty $i", e)
                        FloatArray(0)
                    }
                    playIndex = i
                    cb.onSentence(i)
                    kick(false) // generator muze pokracovat dal
                    var off = 0
                    while (off < pcm.size && g == playGen) {
                        if (paused) { Thread.sleep(50); continue }
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastDiag > 1000) { lastDiag = now; diag(c, false) }
                        val n = minOf(4800, pcm.size - off)
                        val w = track.write(pcm, off, n, AudioTrack.WRITE_NON_BLOCKING)
                        if (w < 0) break
                        if (w == 0) Thread.sleep(10)
                        off += w
                    }
                    written += off
                    i++
                }
                if (g == playGen && i >= sentences.size) {
                    while (g == playGen && (track.playbackHeadPosition.toLong() and 0xffffffffL) < written) Thread.sleep(50)
                    if (g == playGen) cb.onDone()
                }
            } catch (_: InterruptedException) {
            } catch (e: Throwable) {
                CrashLog.note(ctx, "Přehrávání selhalo", e)
                if (g == playGen) cb.onError("Přehrávání selhalo: ${e.message}")
            }
        }
    }

    private fun diag(c: AudioCache, waiting: Boolean) {
        val speed = throughput().takeIf { it > 0 } ?: (if (genSec > 0.5) audioSec / genSec else 0.0)
        val ahead = readyAhead(c)
        val sp = if (speed > 0) " · generuje %.1f×".format(speed) else ""
        cb.onDiag(
            when {
                waiting -> "Připravuji hlas…$sp"
                paused -> "Pauza · připraveno dopředu %.0f s$sp".format(ahead)
                ahead >= 600 -> "Připraveno dopředu přes 10 min$sp"
                else -> "Připraveno dopředu %.0f s$sp".format(ahead)
            }
        )
    }

    override fun prepare(sentences: List<String>, from: Int, rate: Float) {
        // pauza + posun: prehravac zastavit, generator pripravuje od nove pozice
        stopPlayer(400)
        this.sentences = sentences
        playIndex = from
        kick(cancel = true)
        ensureGenerator()
    }

    override fun pause(): Boolean {
        val pl = player ?: return false
        if (!pl.isAlive) return false
        paused = true
        try { track.pause() } catch (_: Exception) {}
        cache?.let { diag(it, false) }
        return true
    }

    override fun resume(rate: Float): Boolean {
        val pl = player ?: return false
        if (!pl.isAlive || !paused) return false
        this.rate = rate
        applyRate()
        paused = false
        try { track.play() } catch (_: Exception) {}
        return true
    }

    private fun applyRate() {
        try {
            track.playbackParams = PlaybackParams().setSpeed(rate).setPitch(1f)
        } catch (_: Exception) {
        }
    }

    private fun stopPlayer(ms: Long) {
        playGen++
        paused = false
        val pl = player
        player = null
        pl?.interrupt()
        try { track.pause(); track.flush() } catch (_: Exception) {}
        try { pl?.join(ms) } catch (_: InterruptedException) {}
    }

    /** zastavi prehravani; generator bezi dal jen pri priprave cele knihy */
    override fun stop() {
        stopPlayer(300)
        if (!wholeBook) kick(cancel = true)
    }

    override fun setRate(rate: Float, sentences: List<String>, current: Int) {
        this.rate = rate
        applyRate()
    }

    override fun release() {
        // model se smi zavrit az po skonceni generovani, jinak aplikace spadne
        stopPlayer(2000)
        stopGenerator(5000)
        try { track.release() } catch (_: Exception) {}
        synchronized(lock) { voice?.close(); voice = null }
    }

    companion object {
        /** dlouhe vety rozdeli na kratsi kusy (rychlejsi start, mensi riziko zkomoleni) */
        fun splitForVoice(text: String, max: Int = 150): List<String> {
            if (text.length <= max) return listOf(text)
            val out = ArrayList<String>()
            var rest = text.trim()
            while (rest.length > max) {
                var cut = -1
                for (sep in listOf("; ", ": ", ", ", " – ", " - ")) {
                    val c = rest.lastIndexOf(sep, max)
                    if (c > max / 3) { cut = c + 1; break }
                }
                if (cut < 0) cut = rest.lastIndexOf(' ', max).takeIf { it > max / 3 } ?: max
                out += rest.substring(0, cut).trim()
                rest = rest.substring(cut).trim()
            }
            if (rest.isNotEmpty()) out += rest
            return out
        }

        fun voiceSampleFile(ctx: Context) = File(ctx.filesDir, "vzorek_hlasu.f32")

        private fun readFloats(f: File): FloatArray {
            val b = f.readBytes()
            val fb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            return FloatArray(fb.remaining()).also { fb.get(it) }
        }

        /** Dekoduje libovolny zvuk (mp3, m4a, wav ...) na mono 24 kHz, max 15 s, a ulozi jako vzorek hlasu. */
        fun importVoiceSample(ctx: Context, uri: Uri): Float {
            val ex = MediaExtractor()
            ex.setDataSource(ctx, uri, null)
            var track = -1
            for (i in 0 until ex.trackCount) {
                if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { track = i; break }
            }
            if (track < 0) throw IllegalStateException("V souboru není zvuk.")
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(fmt, null, null, 0)
            codec.start()
            var sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmFloat = false
            val mono = ArrayList<Float>()
            val info = MediaCodec.BufferInfo()
            var inDone = false
            var outDone = false
            val limitSec = 16
            while (!outDone) {
                if (!inDone) {
                    val ii = codec.dequeueInputBuffer(10000)
                    if (ii >= 0) {
                        val buf = codec.getInputBuffer(ii)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true
                        } else {
                            codec.queueInputBuffer(ii, 0, n, ex.sampleTime, 0); ex.advance()
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10000)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = codec.outputFormat
                    sr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    pcmFloat = of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                } else if (oi >= 0) {
                    val ob = codec.getOutputBuffer(oi)!!.order(ByteOrder.LITTLE_ENDIAN)
                    ob.position(info.offset); ob.limit(info.offset + info.size)
                    if (pcmFloat) {
                        val fb = ob.asFloatBuffer()
                        while (fb.remaining() >= ch) { var s = 0f; repeat(ch) { s += fb.get() }; mono += s / ch }
                    } else {
                        val sb = ob.asShortBuffer()
                        while (sb.remaining() >= ch) { var s = 0f; repeat(ch) { s += sb.get() / 32768f }; mono += s / ch }
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                    if (mono.size > sr * limitSec) outDone = true
                }
            }
            codec.stop(); codec.release(); ex.release()
            if (mono.size < sr * 2) throw IllegalStateException("Vzorek je moc krátký – potřebuju aspoň 5 s, ideálně 10–15 s.")

            // prevzorkovani na 24 kHz (linearni)
            val outN = (mono.size.toLong() * 24000 / sr).toInt().coerceAtMost(24000 * 15)
            val out = FloatArray(outN)
            val ratio = sr.toDouble() / 24000
            for (i in 0 until outN) {
                val p = i * ratio
                val i0 = p.toInt().coerceAtMost(mono.size - 1)
                val i1 = (i0 + 1).coerceAtMost(mono.size - 1)
                val fr = (p - i0).toFloat()
                out[i] = mono[i0] * (1 - fr) + mono[i1] * fr
            }
            // hlasitost na rozumnou uroven
            val peak = out.maxOf { kotlin.math.abs(it) }.coerceAtLeast(1e-4f)
            val g = (0.9f / peak).coerceAtMost(10f)
            for (i in out.indices) out[i] *= g

            val bb = ByteBuffer.allocate(out.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            bb.asFloatBuffer().put(out)
            voiceSampleFile(ctx).writeBytes(bb.array())
            return out.size / 24000f
        }
    }
}

/** Stahne hlasovy model z GitHub Releases (cca 165 MB). */
object ModelDownloader {
    fun download(ctx: Context, progress: (String) -> Unit) {
        val dir = PocketVoice.modelDir(ctx.filesDir).apply { mkdirs() }
        File(dir, ".hotovo").delete()
        val manifest = fetch(PocketVoice.BASE_URL + "manifest.json")
        File(dir, "manifest.json").writeBytes(manifest)
        val files = org.json.JSONObject(String(manifest)).getJSONArray("files")
        val names = (0 until files.length()).map { files.getString(it) }
        val old = File(ctx.filesDir, PocketVoice.OLD_TAG)
        val changed = setOf("lm_main.int8.onnx", "manifest.json")
        names.forEachIndexed { k, name ->
            val dst = File(dir, name)
            val tmp = File(dir, "$name.part")
            val reuse = File(old, name)
            if (name !in changed && reuse.exists() && File(old, ".hotovo").exists()) {
                progress("Přebírám ze staré verze: ${k + 1}/${names.size}")
                reuse.copyTo(dst, overwrite = true)
                return@forEachIndexed
            }
            val conn = java.net.URL(PocketVoice.BASE_URL + name).openConnection() as java.net.HttpURLConnection
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 20000; conn.readTimeout = 60000
            conn.connect()
            if (conn.responseCode != 200) throw IllegalStateException("Stahování selhalo (${conn.responseCode}) u $name")
            val total = conn.contentLengthLong
            var done = 0L
            var lastPct = -1
            conn.inputStream.use { inp ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val pct = if (total > 0) (done * 100 / total).toInt() else 0
                        if (pct != lastPct) {
                            lastPct = pct
                            progress("Stahuji hlas: soubor ${k + 1}/${names.size} · $pct %")
                        }
                    }
                }
            }
            if (total > 0 && done != total) throw IllegalStateException("Neúplné stažení $name")
            dst.delete(); tmp.renameTo(dst)
        }
        File(dir, ".hotovo").writeText("ok")
        old.deleteRecursively()
    }

    private fun fetch(url: String): ByteArray {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        c.instanceFollowRedirects = true
        c.connectTimeout = 20000; c.readTimeout = 60000
        if (c.responseCode != 200) throw IllegalStateException("Model zatím není připravený (${c.responseCode}).")
        return c.inputStream.use { it.readBytes() }
    }
}
