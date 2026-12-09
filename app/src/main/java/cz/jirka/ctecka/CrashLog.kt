package cz.jirka.ctecka

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Zapisuje chyby a pady do souboru, aby se daly po dalsim spusteni ukazat a poslat. */
object CrashLog {
    @Volatile private var installed = false

    private fun file(ctx: Context) = File(ctx.filesDir, "posledni_chyba.txt")

    fun install(ctx: Context) {
        if (installed) return
        installed = true
        val app = ctx.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { write(app, "PÁD APLIKACE (vlákno ${t.name})", e) } catch (_: Throwable) {}
            prev?.uncaughtException(t, e)
        }
    }

    /** chyba, ktera aplikaci neshodila, ale stoji za zaznam */
    fun note(ctx: Context, what: String, e: Throwable) {
        try { write(ctx.applicationContext, what, e) } catch (_: Throwable) {}
    }

    @Synchronized
    private fun write(ctx: Context, what: String, e: Throwable) {
        val sw = StringWriter()
        e.printStackTrace(PrintWriter(sw))
        val time = SimpleDateFormat("d.M. HH:mm:ss", Locale.getDefault()).format(Date())
        val ver = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        } catch (_: Throwable) { "?" }
        val text = "$time · verze $ver · Android ${Build.VERSION.RELEASE} · ${Build.MODEL}\n$what\n$sw\n"
        val f = file(ctx)
        val old = if (f.exists()) f.readText().takeLast(6000) else ""
        f.writeText(old + text)
    }

    /** vrati a smaze ulozene chyby (nebo null) */
    fun take(ctx: Context): String? {
        val f = file(ctx)
        if (!f.exists()) return null
        val t = f.readText()
        f.delete()
        return t.ifBlank { null }
    }
}
