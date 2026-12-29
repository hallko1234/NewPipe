package org.schabi.newpipe.lab

import android.app.Activity
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.HttpDataSource
import com.grack.nanojson.JsonArray
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import com.grack.nanojson.JsonWriter
import java.lang.ref.WeakReference
import org.schabi.newpipe.extractor.services.youtube.ExtractionLab
import org.schabi.newpipe.player.datasource.YoutubeHttpDataSource

/**
 * Maintenance mode: when playback fails twice within five minutes, the app asks whether the AI
 * (on the hub, or in builds without one the user's own, see [LabLocal]) may look into it. If the user agrees, the hub sends small test jobs (fetch a video
 * through a certain route, ask for pieces of it at certain places, wait), this phone carries
 * them out and reports back, round after round, until the AI has found a fix or gives up.
 *
 * The phone only does what is listed in [runTask]; nothing else can be asked of it.
 */
object LabMaintenance {
    private const val TAG = "NewPipeLabMaintenance"
    private const val WINDOW_MS = 5 * 60 * 1000L
    private const val ASK_AGAIN_MS = 30 * 60 * 1000L
    private const val SESSION_MS = 20 * 60 * 1000L
    private const val POLL_MS = 3_000L

    private val main = Handler(Looper.getMainLooper())
    private val errors = ArrayList<JsonObject>()
    private var activity = WeakReference<Activity>(null)

    @Volatile
    private var running = false

    @Volatile
    private var lastAsked = 0L

    fun setActivity(current: Activity) {
        activity = WeakReference(current)
    }

    /** A playback error with everything known about it; two in five minutes raise the question. */
    fun noteError(error: JsonObject) {
        try {
            val now = System.currentTimeMillis()
            val recent: Int
            synchronized(errors) {
                errors.add(error)
                while (errors.size > 6) {
                    errors.removeAt(0)
                }
                recent = errors.count { now - it.getLong("ts", 0) < WINDOW_MS }
            }
            if ((Lab.hasHub || LabLocal.aiReady()) && !running && recent >= 2 &&
                now - lastAsked > ASK_AGAIN_MS
            ) {
                lastAsked = now
                main.post { activity.get()?.let { ask(it) } }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "noteError failed", t)
        }
    }

    fun ask(current: Activity) {
        if (!Lab.hasHub && !LabLocal.aiReady()) {
            Toast.makeText(
                current,
                "Der Wartungsmodus braucht die KI: im Menü „Lab“ einen Schlüssel und ein Monatslimit eintragen.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (running) {
            Toast.makeText(current, "Der Wartungsmodus läuft schon.", Toast.LENGTH_LONG).show()
            return
        }
        try {
            AlertDialog.Builder(current)
                .setTitle("Wartungsmodus")
                .setMessage(
                    "Beim Abspielen gab es Fehler. Soll die KI das jetzt untersuchen?\n\n" +
                        "Sie testet dafür im Hintergrund die betroffenen Videos an diesem Handy " +
                        "(holen, an verschiedenen Stellen anfragen, andere Wege probieren) und " +
                        "ändert bei Erfolg das Modul. Das dauert einige Minuten, braucht etwas " +
                        "Datenvolumen und kostet KI-Guthaben. Die App kann dabei normal " +
                        "weiterbenutzt werden."
                )
                .setPositiveButton("Ja") { _, _ -> start() }
                .setNegativeButton("Nein", null)
                .show()
        } catch (t: Throwable) {
            Log.w(TAG, "could not ask", t)
        }
    }

    private fun start() {
        if (running) {
            return
        }
        running = true
        Thread({
            val result = try {
                if (Lab.hasHub) {
                    session()
                } else {
                    toast("Wartungsmodus läuft – die KI testet im Hintergrund")
                    LabLocal.maintenance(synchronized(errors) { ArrayList(errors) })
                }
            } catch (t: Throwable) {
                Log.w(TAG, "session failed", t)
                "Wartungsmodus abgebrochen: " + t.toString().take(120)
            }
            running = false
            show(result)
            Lab.syncNow()
        }, "lab-maintenance").start()
    }

    private fun show(text: String) {
        main.post {
            try {
                val current = activity.get()
                if (current != null && !current.isFinishing) {
                    AlertDialog.Builder(current).setTitle("Wartungsmodus")
                        .setMessage(text.take(1500)).setPositiveButton("OK", null).show()
                } else {
                    Toast.makeText(Lab.context, text.take(200), Toast.LENGTH_LONG).show()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "could not show the result", t)
            }
        }
    }

    private fun toast(text: String) {
        main.post { Toast.makeText(Lab.context, text, Toast.LENGTH_LONG).show() }
    }

    /** One session: tell the hub what happened, then carry out its jobs until it is done. */
    private fun session(): String {
        val begin = JsonObject()
        begin["errors"] = JsonArray().also { list -> synchronized(errors) { list.addAll(errors) } }
        begin["module"] = ExtractionLab.getVersion()
        begin["build"] = Lab.LAB_BUILD
        begin["net"] = ExtractionLab.getHost().network()
        begin["order"] = JsonArray().also { list -> ExtractionLab.plan().forEach { list.add(it.name) } }
        val answer = Lab.hubPost("/wartung", JsonWriter.string(JsonObject().also { it["start"] = begin }))
            ?: return "Wartungsmodus: Server nicht erreichbar."
        val session = JsonParser.`object`().from(answer).getString("session")
            ?: return "Wartungsmodus: Der Server hat die Sitzung nicht angenommen."
        toast("Wartungsmodus läuft – die KI testet im Hintergrund")

        val deadline = System.currentTimeMillis() + SESSION_MS
        var rounds = 0
        while (System.currentTimeMillis() < deadline) {
            val text = Lab.hubGet("/wartung/next?session=$session")
            if (text == null) {
                Thread.sleep(POLL_MS)
                continue
            }
            val next = JsonParser.`object`().from(text)
            if (next.has("done")) {
                return next.getString("text", "Wartungsmodus beendet.")
            }
            if (!next.has("job")) {
                Thread.sleep(POLL_MS)
                continue
            }
            rounds++
            toast("Wartungsmodus: Runde $rounds")
            val results = JsonArray()
            for (item in next.getArray("tasks").take(10)) {
                results.add(runTask(item as? JsonObject ?: JsonObject()))
            }
            val report = JsonObject()
            report["session"] = session
            report["job"] = next.getInt("job", 0)
            report["results"] = results
            Lab.hubPost("/wartung/result", JsonWriter.string(report))
        }
        return "Wartungsmodus: Zeit abgelaufen, die KI ist nicht fertig geworden."
    }

    /** Everything the hub can ask this phone to do. */
    internal fun runTask(task: JsonObject): JsonObject {
        val out = JsonObject()
        val op = task.getString("op", "")
        out["op"] = op
        val started = System.currentTimeMillis()
        try {
            when (op) {
                // Ask the extractor module (e.g. "probe": fetch a video through one route)
                "module" -> {
                    val args = task.getArray("args").map { it ?: "" }.toTypedArray()
                    val answer = ExtractionLab.callModuleOrThrow(task.getString("name", ""), *args)
                    out["answer"] = answer?.toString()?.take(20_000)
                }
                // Ask for small pieces of a stream at certain byte positions, exactly the way
                // the player does, and note how the server answers
                "range" -> out["codes"] = ranges(
                    task.getString("key", ""),
                    task.getArray("offsets").mapNotNull { (it as? Number)?.toLong() }.take(8)
                )
                "sleep" -> Thread.sleep(task.getLong("ms", 0).coerceIn(0, 70_000))
                "info" -> {
                    out["module"] = ExtractionLab.getVersion()
                    out["net"] = ExtractionLab.getHost().network()
                    out["order"] = ExtractionLab.plan().joinToString(",") { it.name }
                }
                else -> out["error"] = "unknown op"
            }
        } catch (t: Throwable) {
            out["error"] = (t.javaClass.simpleName + ": " + t.message).take(300)
        }
        out["ms"] = System.currentTimeMillis() - started
        return out
    }

    private fun ranges(key: String, offsets: List<Long>): JsonArray {
        val url = ExtractionLab.callModule("probeUrl", key) as? String
            ?: throw IllegalArgumentException("unknown key $key")
        val host = Uri.parse(url).host ?: ""
        require(host.endsWith(".googlevideo.com")) { "not a stream address" }
        val out = JsonArray()
        for (offset in offsets) {
            // the same kind of data source the player uses for these streams
            val source = YoutubeHttpDataSource.Factory()
                .setRangeParameterEnabled(false)
                .setRnParameterEnabled(true)
                .createDataSource()
            val entry = JsonObject()
            entry["offset"] = offset
            try {
                source.open(
                    DataSpec.Builder().setUri(Uri.parse(url)).setPosition(offset).setLength(4096).build()
                )
                val buffer = ByteArray(4096)
                entry["bytes"] = source.read(buffer, 0, buffer.size)
                entry["code"] = 206
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
                entry["code"] = e.responseCode
            } catch (e: Exception) {
                entry["error"] = (e.javaClass.simpleName + ": " + e.message).take(160)
            } finally {
                try {
                    source.close()
                } catch (e: Exception) {
                    // nothing to do
                }
            }
            out.add(entry)
        }
        return out
    }
}
