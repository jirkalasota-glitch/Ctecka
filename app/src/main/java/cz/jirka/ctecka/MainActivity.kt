package cz.jirka.ctecka

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

class MainActivity : ComponentActivity(), ReaderService.Listener {

    private var svc: ReaderService? = null
    private var pendingUri: Uri? = null

    private lateinit var tvTitle: TextView
    private lateinit var tvText: TextView
    private lateinit var tvNext: TextView
    private lateinit var tvPos: TextView
    private lateinit var tvRate: TextView
    private lateinit var tvLoading: TextView
    private lateinit var tvDiag: TextView
    private lateinit var progress: ProgressBar
    private lateinit var seek: SeekBar
    private lateinit var btnPlay: Button
    private var dragging = false

    private val openDoc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) openBook(uri)
    }

    private val askNotif = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val pickVoice = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) svc?.importVoiceSample(uri)
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = (binder as ReaderService.LocalBinder).service
            svc = s
            s.listener = this@MainActivity
            pendingUri?.let { s.load(it); pendingUri = null }
            onLoading(s.loadingMsg)
            onState()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            svc = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvTitle = findViewById(R.id.tvTitle)
        tvText = findViewById(R.id.tvText)
        tvNext = findViewById(R.id.tvNext)
        tvPos = findViewById(R.id.tvPos)
        tvRate = findViewById(R.id.tvRate)
        tvLoading = findViewById(R.id.tvLoading)
        tvDiag = findViewById(R.id.tvDiag)
        progress = findViewById(R.id.progress)
        seek = findViewById(R.id.seek)
        btnPlay = findViewById(R.id.btnPlay)

        btnPlay.setOnClickListener { svc?.toggle() }
        findViewById<Button>(R.id.btnPrev).apply {
            setOnClickListener { svc?.let { it.seek(it.index - 1) } }
            setOnLongClickListener { svc?.let { it.seek(it.index - 20) }; true }
        }
        findViewById<Button>(R.id.btnNext).apply {
            setOnClickListener { svc?.let { it.seek(it.index + 1) } }
            setOnLongClickListener { svc?.let { it.seek(it.index + 20) }; true }
        }
        findViewById<Button>(R.id.btnSlower).setOnClickListener { svc?.changeRate(-0.1f) }
        findViewById<Button>(R.id.btnFaster).setOnClickListener { svc?.changeRate(+0.1f) }
        findViewById<Button>(R.id.btnOpen).setOnClickListener {
            openDoc.launch(arrayOf("application/pdf", "text/plain", "application/epub+zip", "application/octet-stream"))
        }
        findViewById<Button>(R.id.btnVoice).setOnClickListener { voiceMenu() }

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) showPos(p)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { dragging = true }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                dragging = false
                svc?.seek(seek.progress)
            }
        })

        if (Build.VERSION.SDK_INT >= 33) askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)

        CrashLog.install(this)
        CrashLog.take(this)?.let { log -> showCrash(log) }

        handleIntent(intent)
        bindService(Intent(this, ReaderService::class.java), conn, Context.BIND_AUTO_CREATE)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        if (i?.action == Intent.ACTION_VIEW) i.data?.let { openBook(it) }
    }

    private fun openBook(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
        }
        val s = svc
        if (s != null) s.load(uri) else pendingUri = uri
    }

    private fun voiceMenu() {
        val s = svc ?: return
        val pocket = s.voiceMode == ReaderService.VOICE_POCKET
        val oldModel = PocketVoice.hasOldModel(filesDir) && !s.pocketModelReady()
        val model = when {
            s.pocketModelReady() -> "stažený"
            oldModel -> "potřebuje aktualizaci"
            else -> "nestažený (165 MB)"
        }
        val sample = if (s.pocketSampleReady()) "vzorek nahraný" else "chybí vzorek"
        val prepItem = when {
            s.book == null -> "Připravit celou knihu předem (nejdřív otevři knihu)"
            s.prepRunning -> "Zastavit přípravu knihy (${if (s.prepTotal > 0) s.prepDone * 100 / s.prepTotal else 0} %)"
            else -> "Připravit celou knihu předem (šetří baterii při čtení)"
        }
        val mb = s.preparedAudioBytes() / (1024 * 1024)
        val items = arrayOf(
            prepItem,
            "Smazat připravené audio této knihy ($mb MB)",
            (if (!pocket) "✓ " else "") + "Hlas telefonu",
            (if (pocket) "✓ " else "") + "Vlastní hlas – $model, $sample",
            "Vybrat vzorek hlasu (10–15 s nahrávky)…",
            when {
                s.pocketModelReady() -> "Stáhnout hlasový model znovu"
                oldModel -> "Aktualizovat hlas – úspornější (76 MB)"
                else -> "Stáhnout hlasový model (165 MB)"
            },
            "Nastavení hlasu telefonu",
        )
        android.app.AlertDialog.Builder(this)
            .setTitle("Hlas")
            .setItems(items) { _, which ->
                when (which - 2) {
                    -2 -> when {
                        s.book == null -> {}
                        s.prepRunning -> s.stopPrepareBook()
                        else -> askPrepare()
                    }
                    -1 -> android.app.AlertDialog.Builder(this)
                        .setMessage("Smazat připravené audio této knihy ($mb MB)? Při dalším čtení se bude znovu generovat.")
                        .setPositiveButton("Smazat") { _, _ -> s.deletePreparedAudio() }
                        .setNegativeButton("Zrušit", null)
                        .show()
                    0 -> s.setVoice(ReaderService.VOICE_SYSTEM)
                    1 -> when {
                        !s.pocketModelReady() -> askDownload()
                        !s.pocketSampleReady() -> {
                            Toast.makeText(this, "Vyber nahrávku hlasu, kterým se má číst (10–15 s čisté řeči).", Toast.LENGTH_LONG).show()
                            pickVoice.launch(arrayOf("audio/*"))
                        }
                        else -> s.setVoice(ReaderService.VOICE_POCKET)
                    }
                    2 -> pickVoice.launch(arrayOf("audio/*"))
                    3 -> askDownload()
                    4 -> try {
                        startActivity(Intent("com.android.settings.TTS_SETTINGS"))
                    } catch (e: Exception) {
                        Toast.makeText(this, "Nastavení → Usnadnění → Převod textu na řeč", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .show()
    }

    private fun showCrash(log: String) {
        val tv = TextView(this).apply {
            text = log
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(40, 20, 40, 20)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Minule se něco pokazilo")
            .setView(android.widget.ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Kopírovat") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("chyba", log))
                Toast.makeText(this, "Zkopírováno – vlož to Claudovi", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Zavřít", null)
            .show()
    }

    private fun askPrepare() {
        val s = svc ?: return
        if (s.voiceMode != ReaderService.VOICE_POCKET || !s.pocketReady()) {
            Toast.makeText(this, "Nejdřív zapni vlastní hlas (Hlas → Vlastní hlas).", Toast.LENGTH_LONG).show()
            return
        }
        val b = s.book ?: return
        val chars = b.sentences.sumOf { it.length }
        val hours = chars / 14.0 / 3600.0     // cca 14 znaku za sekundu reci
        android.app.AlertDialog.Builder(this)
            .setTitle("Připravit celou knihu?")
            .setMessage(
                "Kniha má zhruba %.1f h poslechu (cca %d MB). Telefon ji namluví postupně dopředu – ".format(hours, (hours * 14).toInt()) +
                        "funguje to i se zamčenou obrazovkou nebo s aplikací na pozadí.\n\n" +
                        "Nejlíp přes noc na nabíječce. Bez nabíječky se příprava sama zastaví pod 15 % baterie.\n\n" +
                        "Čtení pak běží z hotových souborů a skoro nebere baterii."
            )
            .setPositiveButton("Připravit") { _, _ -> s.startPrepareBook() }
            .setNegativeButton("Zrušit", null)
            .show()
    }

    private fun askDownload() {
        android.app.AlertDialog.Builder(this)
            .setTitle("Stáhnout hlasový model?")
            .setMessage(
                if (PocketVoice.hasOldModel(filesDir)) "Nová verze hlasu bere méně baterie. Stáhne se asi 76 MB, zbytek se převezme."
                else "Model má asi 165 MB a stáhne se jen jednou. Doporučuju Wi-Fi."
            )
            .setPositiveButton("Stáhnout") { _, _ -> svc?.downloadModel() }
            .setNegativeButton("Zrušit", null)
            .show()
    }

    override fun onState() {
        val s = svc ?: return
        val b = s.book
        tvRate.text = String.format("%.1f×", s.rate)
        val prep = if (s.prepRunning && s.prepTotal > 0)
            "Příprava knihy: %d %% (%d z %d vět)".format(s.prepDone * 100 / s.prepTotal, s.prepDone, s.prepTotal) +
                    (s.prepEtaText()?.let { " · zbývá ~$it" } ?: "") else null
        val d = listOfNotNull(prep, if (s.voiceMode == ReaderService.VOICE_POCKET) s.diag else null)
            .joinToString("\n").ifEmpty { null }
        tvDiag.text = d ?: ""
        tvDiag.visibility = if (d != null) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.btnVoice).text =
            if (s.voiceMode == ReaderService.VOICE_POCKET) "Hlas: vlastní" else "Hlas: telefon"
        btnPlay.text = if (s.playing) "⏸" else "▶"
        if (b == null) {
            tvTitle.text = "Čtečka"
            tvText.text = "Otevři knihu (PDF, EPUB nebo TXT) tlačítkem dole."
            tvNext.text = ""
            tvPos.text = ""
            seek.max = 0
            return
        }
        tvTitle.text = b.title
        tvText.text = b.sentences.getOrNull(s.index) ?: ""
        tvNext.text = b.sentences.getOrNull(s.index + 1) ?: ""
        seek.max = (b.sentences.size - 1).coerceAtLeast(0)
        if (!dragging) {
            seek.progress = s.index
            showPos(s.index)
        }
    }

    private fun showPos(i: Int) {
        val b = svc?.book ?: return
        val n = b.sentences.size
        val pct = if (n > 0) i * 100 / n else 0
        tvPos.text = "věta ${i + 1} z $n · $pct %"
        if (dragging) tvText.text = b.sentences.getOrNull(i) ?: ""
    }

    override fun onLoading(msg: String?) {
        val on = msg != null
        progress.visibility = if (on) View.VISIBLE else View.GONE
        tvLoading.visibility = if (on) View.VISIBLE else View.GONE
        tvLoading.text = msg ?: ""
    }

    override fun onError(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    override fun onDestroy() {
        svc?.listener = null
        try { unbindService(conn) } catch (_: Exception) {}
        super.onDestroy()
    }
}
