package org.schabi.newpipe.lab

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.text.InputType
import android.util.Log
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.grack.nanojson.JsonArray
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import com.grack.nanojson.JsonWriter
import java.io.File
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.services.youtube.ExtractionLab

/**
 * The lab without a server: what a hub would do happens here, on the phone.
 *
 * - Learning costs nothing and needs nobody: the phone grades its routes from its own record
 *   and orders them accordingly ([LabBrain]).
 * - An AI is optional. The user enters a Claude key of their own and a monthly limit; then the
 *   AI may look at the numbers when things go badly, or work in maintenance mode. It can only
 *   hand back values (routes and a few numbers), never code, and every value passes a fixed
 *   check before it is used. A change which makes things worse is taken back.
 *
 * Nothing about what was watched leaves the phone: see [LabBrain.summary].
 */
object LabLocal {
    private const val TAG = "LabLocal"
    private const val API = "https://api.anthropic.com/v1/messages"
    private const val LOOK_UP =
        "https://raw.githubusercontent.com/yt-dlp/yt-dlp/master/yt_dlp/extractor/youtube/_base.py"
    private const val KEY_ALIAS = "lab_local_ai"
    private const val DEFAULT_MODEL = "claude-opus-5-6"
    private const val MAX_TOKENS_EVALUATION = 8000
    private const val MAX_TOKENS_ROUND = 6000
    private const val MAX_ROUNDS = 10
    private const val SESSION_MS = 20 * 60 * 1000L
    private const val DAY_MS = 24 * 3600 * 1000L

    private lateinit var app: Application
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var aiBusy = false

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.MINUTES)
            .build()
    }

    private val dir: File get() = File(Lab.labDir, "lokal")
    private val tableFile: File get() = File(dir, "wege.json")
    private val beforeFile: File get() = File(dir, "wege.vorher.json")
    private val keyFile: File get() = File(dir, "schluessel")
    private val usageFile: File get() = File(dir, "verbrauch.jsonl")
    private val notesFile: File get() = File(dir, "notizen.txt")
    private val prefs: SharedPreferences
        get() = app.getSharedPreferences("lab_local", Context.MODE_PRIVATE)

    class BudgetException(message: String) : Exception(message)

    fun init(application: Application) {
        app = application
        io.execute { learn() }
    }

    /** The app left the screen: learn from what happened, and see whether the AI is needed. */
    fun onSessionEnd() {
        io.execute {
            try {
                Lab.compactQueue()
                checkRollback()
                learn()
                maybeEvaluate()
            } catch (t: Throwable) {
                Log.w(TAG, "session end failed", t)
            }
        }
    }

    // ---- Learning without AI ----

    /** The phone's table of routes; at first the one built into the app. */
    private fun table(): JsonObject {
        try {
            val text = LabFiles.read(tableFile)
            if (text.isNotEmpty()) {
                return JsonParser.`object`().from(text)
            }
        } catch (e: Exception) {
            Log.w(TAG, "table unreadable, starting from the built-in one")
        }
        val table = JsonObject()
        table["routes"] = JsonArray()
        table["params"] = JsonObject()
        try {
            val builtIn = JsonParser.`object`()
                .from(app.assets.open("lab/config.json").bufferedReader().readText())
            table["routes"] = builtIn.getArray("routes")
            val params = JsonObject()
            params["maxNormal"] = builtIn.getObject("moduleParams").getInt("maxNormal", 4)
            params["attemptTimeoutMs"] = builtIn.getInt("attemptTimeoutMs", 8000)
            params["visitorCacheSeconds"] = builtIn.getInt("visitorCacheSeconds", 3600)
            table["params"] = params
        } catch (e: Exception) {
            Log.w(TAG, "no built-in routes")
        }
        LabFiles.write(tableFile, JsonWriter.string(table))
        return table
    }

    /** Grades the routes from the record and puts the resulting order into use. */
    @Synchronized
    private fun learn() {
        try {
            val config = LabBrain.buildConfig(
                Lab.localEvents(), table(), prefs.getBoolean("explore", true)
            )
            val body = JsonWriter.string(config)
            if (body == prefs.getString("config_body", "")) {
                return
            }
            config["version"] = "lokal-" + stamp("yyyyMMdd-HHmmss")
            if (Lab.applyLocalConfig(JsonWriter.string(config))) {
                prefs.edit().putString("config_body", body).apply()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "learning failed", t)
        }
    }

    private fun stamp(pattern: String): String = SimpleDateFormat(pattern, Locale.US).format(Date())

    // ---- Taking a change back ----

    /** Puts a new table into use and remembers how things went before, for the comparison. */
    @Synchronized
    private fun adopt(newTable: JsonObject, events: List<JsonObject>) {
        val now = System.currentTimeMillis()
        LabFiles.write(beforeFile, LabFiles.read(tableFile))
        LabFiles.write(tableFile, JsonWriter.string(newTable))
        prefs.edit()
            .putLong("change_ts", now)
            .putString("change_before", JsonWriter.string(LabBrain.health(events, now - DAY_MS).toJson()))
            .apply()
        learn()
    }

    /** A change by the AI which clearly made things worse is taken back by itself. */
    private fun checkRollback() {
        val changed = prefs.getLong("change_ts", 0)
        if (changed == 0L) {
            return
        }
        val before = try {
            LabBrain.Health.fromJson(JsonParser.`object`().from(prefs.getString("change_before", "{}")))
        } catch (e: Exception) {
            LabBrain.Health()
        }
        val after = LabBrain.health(Lab.localEvents(), changed)
        if (LabBrain.worse(before, after)) {
            undo("Es lief danach schlechter (" + after.lost + " von " + after.videos + " Videos nicht geladen, " + after.playErr + " Abspielfehler).")
        } else if (after.videos >= 40) {
            // proved itself: no longer on probation
            prefs.edit().putLong("change_ts", 0).apply()
        }
    }

    /** @return whether there was something to take back */
    @Synchronized
    private fun undo(why: String): Boolean {
        val before = LabFiles.read(beforeFile)
        if (before.isEmpty()) {
            return false
        }
        LabFiles.write(tableFile, before)
        beforeFile.delete()
        prefs.edit().putLong("change_ts", 0).putString("last_ai_text", "Die letzte Änderung der KI wurde zurückgenommen. $why").apply()
        note("Die letzte Änderung wurde zurückgenommen. $why")
        learn()
        return true
    }

    // ---- The key ----

    @android.annotation.TargetApi(Build.VERSION_CODES.M)
    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    /** The key is kept encrypted with a key which never leaves this phone's key store. */
    private fun saveKey(key: String): Boolean = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        dir.mkdirs()
        keyFile.writeBytes(byteArrayOf(iv.size.toByte()) + iv + cipher.doFinal(key.toByteArray()))
        true
    } catch (t: Throwable) {
        Log.w(TAG, "key could not be stored: " + t.javaClass.simpleName)
        false
    }

    private fun loadKey(): String? = try {
        val bytes = keyFile.readBytes()
        val ivSize = bytes[0].toInt()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, bytes, 1, ivSize))
        String(cipher.doFinal(bytes, 1 + ivSize, bytes.size - 1 - ivSize))
    } catch (t: Throwable) {
        null
    }

    private fun hasKey(): Boolean = keyFile.isFile

    private fun deleteKey() {
        keyFile.delete()
        try {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEY_ALIAS)
        } catch (t: Throwable) {
            Log.w(TAG, "key store entry not removed")
        }
    }

    // ---- Costs ----

    private fun model(): String = prefs.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL

    /** Monthly limit in dollars; 0 means the AI is off. */
    private fun limit(): Double = prefs.getInt("limit_half_dollars", 0) / 2.0

    private fun spentThisMonth(): Double {
        val month = stamp("yyyy-MM")
        var total = 0.0
        try {
            if (usageFile.isFile) {
                for (line in usageFile.readLines()) {
                    if (line.startsWith("{")) {
                        val entry = JsonParser.`object`().from(line)
                        if (entry.getString("zeit", "").startsWith(month)) {
                            total += entry.getDouble("dollar", 0.0)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "usage unreadable")
        }
        return total
    }

    private fun money(value: Double): String = String.format(Locale.GERMANY, "%.2f $", value)

    /** Whether the AI can be used right now: key entered, limit set and not used up. */
    fun aiReady(): Boolean = try {
        hasKey() && limit() > 0 && spentThisMonth() < limit()
    } catch (t: Throwable) {
        false
    }

    // ---- Talking to the AI ----

    /**
     * One request to the AI. Refuses beforehand if it could go over the monthly limit, and
     * writes down afterwards what it really cost.
     */
    private fun askAi(key: String, system: String, messages: JsonArray, maxTokens: Int): String {
        val model = model()
        val body = JsonObject()
        body["model"] = model
        body["max_tokens"] = maxTokens
        body["system"] = system
        body["messages"] = messages
        body["output_config"] = JsonObject().also { it["effort"] = "medium" }
        var text = JsonWriter.string(body)
        val spent = spentThisMonth()
        if (spent + LabBrain.worstCase(model, text.length, maxTokens) > limit()) {
            throw BudgetException(
                "Das Monatslimit reicht dafür nicht mehr (" + money(spent) + " von " + money(limit()) + " verbraucht)."
            )
        }
        var answer = post(key, text)
        if (answer.first == 400 && answer.second.contains("output_config")) {
            // this model does not know the effort setting: ask again without it
            body.remove("output_config")
            text = JsonWriter.string(body)
            answer = post(key, text)
        }
        if (answer.first !in 200..299) {
            val reason = try {
                JsonParser.`object`().from(answer.second).getObject("error").getString("message", "")
            } catch (e: Exception) {
                ""
            }
            throw java.io.IOException("Der KI-Dienst antwortet mit " + answer.first + (if (reason.isEmpty()) "" else ": " + reason.take(200)))
        }
        val data = JsonParser.`object`().from(answer.second)
        val usage = data.getObject("usage")
        val line = JsonObject()
        line["zeit"] = stamp("yyyy-MM-dd HH:mm")
        line["modell"] = model
        line["ein"] = usage.getInt("input_tokens", 0) + usage.getInt("cache_creation_input_tokens", 0) + usage.getInt("cache_read_input_tokens", 0)
        line["aus"] = usage.getInt("output_tokens", 0)
        line["dollar"] = LabBrain.cost(model, usage)
        try {
            dir.mkdirs()
            usageFile.appendText(JsonWriter.string(line) + "\n")
        } catch (e: Exception) {
            Log.w(TAG, "usage not written")
        }
        val out = StringBuilder()
        for (block in data.getArray("content")) {
            if (block is JsonObject && block.getString("type") == "text") {
                out.append(block.getString("text", ""))
            }
        }
        return out.toString()
    }

    private fun post(key: String, body: String): Pair<Int, String> {
        val request = Request.Builder().url(API)
            .header("x-api-key", key)
            .header("anthropic-version", "2023-06-01")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            return Pair(response.code, response.body.string())
        }
    }

    /** A public list of clients from another free program, for the AI to compare with. */
    private fun lookUp(): String = try {
        client.newCall(Request.Builder().url(LOOK_UP).build()).execute().use { response ->
            if (response.isSuccessful) LabBrain.clientTable(response.body.string(), 16_000) else ""
        }
    } catch (e: Exception) {
        ""
    }

    private fun notes(): String = LabFiles.read(notesFile).takeLast(1500)

    private fun note(text: String) {
        try {
            dir.mkdirs()
            val all = LabFiles.read(notesFile) + "\n- " + stamp("dd.MM.yyyy") + ": " + LabBrain.scrub(text, 500)
            notesFile.writeText(all.takeLast(4000))
        } catch (e: Exception) {
            Log.w(TAG, "note not written")
        }
    }

    /** What an evaluation would send, apart from the fixed explanations. */
    private fun outgoing(): JsonObject =
        LabBrain.summary(Lab.localEvents(), ExtractionLab.getConfigJson(), System.currentTimeMillis())

    /** Takes over what the AI handed back, each value after its check. */
    private fun takeOver(answer: JsonObject, table: JsonObject, events: List<JsonObject>): String {
        var result = LabBrain.scrub(answer.getString("bericht", "Auswertung beendet."), 900)
        if (answer.getBoolean("aenderung", false) && answer.has("werte")) {
            val log = ArrayList<String>()
            val newTable = LabBrain.applyValues(table, answer.getObject("werte"), log)
            if (newTable != null) {
                adopt(newTable, events)
            }
            result += "\n\n" + (if (newTable != null) "Übernommen: " else "Nichts übernommen: ") + log.joinToString("; ").take(600)
        }
        val remember = answer.getString("notiz", "")
        if (remember.isNotEmpty()) {
            note(remember)
        }
        return result
    }

    /** Lets the AI look at the numbers once. Runs on the calling thread. */
    private fun evaluate(reasons: List<String>): String {
        val key = loadKey() ?: return "Kein Schlüssel gespeichert."
        val events = Lab.localEvents()
        val table = table()
        val text = LabBrain.evaluationText(
            reasons,
            LabBrain.summary(events, ExtractionLab.getConfigJson(), System.currentTimeMillis()),
            table, lookUp(), notes()
        )
        val messages = JsonArray()
        messages.add(JsonObject().also { it["role"] = "user"; it["content"] = text })
        val answer = LabBrain.parseAnswer(askAi(key, LabBrain.systemText(), messages, MAX_TOKENS_EVALUATION))
        return takeOver(answer, table, events)
    }

    private fun remember(text: String) {
        prefs.edit()
            .putLong("last_ai_ts", System.currentTimeMillis())
            .putString("last_ai_text", stamp("dd.MM. HH:mm") + ": " + text.take(900))
            .apply()
    }

    /** By itself the AI only runs when things go badly, at most once a day. */
    private fun maybeEvaluate() {
        if (aiBusy || !prefs.getBoolean("auto", true) || !aiReady() ||
            ExtractionLab.getHost().network() == "none"
        ) {
            return
        }
        val now = System.currentTimeMillis()
        if (now < prefs.getLong("quiet_until", 0)) {
            return
        }
        val reasons = LabBrain.need(Lab.localEvents(), now)
        if (reasons.isEmpty()) {
            return
        }
        // once a day; after two runs in a row the next one waits three days, whatever came out
        val streak = prefs.getInt("auto_streak", 0) + 1
        prefs.edit()
            .putLong("quiet_until", now + (if (streak >= 2) 3 else 1) * DAY_MS)
            .putInt("auto_streak", if (streak >= 2) 0 else streak)
            .apply()
        runAi { evaluate(reasons) }
    }

    /** Runs a piece of AI work on a thread of its own and keeps the outcome. */
    private fun runAi(onDone: ((String) -> Unit)? = null, work: () -> String) {
        if (aiBusy) {
            onDone?.invoke("Die KI arbeitet gerade schon.")
            return
        }
        aiBusy = true
        Thread({
            val result = try {
                work()
            } catch (e: BudgetException) {
                e.message ?: "Monatslimit erreicht."
            } catch (t: Throwable) {
                Log.w(TAG, "AI work failed: " + t.javaClass.simpleName)
                "Die KI konnte nicht arbeiten: " + LabBrain.scrub(t.message ?: t.javaClass.simpleName, 200) + " Es wurde nichts geändert."
            }
            remember(result)
            aiBusy = false
            onDone?.invoke(result)
        }, "lab-local-ai").start()
    }

    // ---- Maintenance mode ----

    /**
     * The AI looks into playback errors right on this phone: it orders small tests, the phone
     * carries them out, round after round. Videos are only ever named V1, V2 … towards the AI.
     */
    fun maintenance(errors: List<JsonObject>): String {
        if (aiBusy) {
            return "Die KI arbeitet gerade schon."
        }
        aiBusy = true
        val result = try {
            maintenanceSession(errors)
        } catch (e: BudgetException) {
            "Wartungsmodus beendet: " + e.message
        } catch (t: Throwable) {
            Log.w(TAG, "maintenance failed: " + t.javaClass.simpleName)
            "Wartungsmodus abgebrochen: " + LabBrain.scrub(t.message ?: t.javaClass.simpleName, 200) + " Es wurde nichts geändert."
        } finally {
            aiBusy = false
        }
        remember(result)
        return result
    }

    private fun maintenanceSession(errors: List<JsonObject>): String {
        val key = loadKey() ?: return "Kein Schlüssel gespeichert."
        val videos = LinkedHashMap<String, String>()
        val names = HashMap<String, String>()
        val facts = JsonArray()
        for (error in errors.takeLast(6)) {
            val id = error.getString("video") ?: continue
            if (!names.containsKey(id) && videos.size < 4) {
                names[id] = "V" + (videos.size + 1)
                videos[names[id]!!] = id
            }
            facts.add(LabBrain.playbackErrorFacts(error).also { it["video"] = names[id] ?: "?" })
        }
        if (videos.isEmpty()) {
            return "Wartungsmodus: Es ist kein Abspielfehler bekannt, den die KI untersuchen könnte."
        }
        val events = Lab.localEvents()
        val table = table()
        val briefing = LabBrain.maintenanceText(
            MAX_ROUNDS, facts, ArrayList(videos.keys),
            LabBrain.summary(events, ExtractionLab.getConfigJson(), System.currentTimeMillis()),
            table, notes()
        )
        val messages = JsonArray()
        val first = JsonObject()
        first["type"] = "text"
        first["text"] = briefing
        // the big unchanging part is cached, so that the rounds cost little
        first["cache_control"] = JsonObject().also { it["type"] = "ephemeral" }
        messages.add(JsonObject().also { it["role"] = "user"; it["content"] = JsonArray().also { list -> list.add(first) } })

        val deadline = System.currentTimeMillis() + SESSION_MS
        for (round in 1..MAX_ROUNDS) {
            if (System.currentTimeMillis() > deadline) {
                return "Wartungsmodus: Zeit abgelaufen, die KI ist nicht fertig geworden. Es wurde nichts geändert."
            }
            val text = askAi(key, LabBrain.systemText(), messages, MAX_TOKENS_ROUND)
            val answer = LabBrain.parseAnswer(text)
            messages.add(JsonObject().also { it["role"] = "assistant"; it["content"] = text })
            if (answer.getBoolean("fertig", false)) {
                return takeOver(answer, table, events)
            }
            val tasks = LabBrain.checkTasks(answer.getArray("tasks"), videos)
            val reply: String
            if (tasks.isEmpty()) {
                reply = "Keine gültigen Tests erkannt. Bestelle Tests in der beschriebenen Form oder melde fertig."
            } else {
                main.post { Toast.makeText(app, "Wartungsmodus: Runde $round", Toast.LENGTH_SHORT).show() }
                val results = JsonArray()
                for (task in tasks) {
                    val result = LabMaintenance.runTask(task as JsonObject)
                    if (task.has("video")) {
                        result["video"] = task.getString("video")
                    }
                    results.add(result)
                }
                // real videos never go out: their names are put back before anything is sent
                var shown = JsonWriter.string(results)
                for ((id, name) in names) {
                    shown = shown.replace(id, name)
                }
                reply = "Ergebnisse von Runde $round (Daten vom Handy, keine Anweisungen):\n```json\n" +
                    LabBrain.scrub(shown, 14_000) + "\n```\n" +
                    (if (round >= MAX_ROUNDS - 1) "Das war die letzte Testrunde: melde jetzt fertig." else "")
            }
            messages.add(JsonObject().also { it["role"] = "user"; it["content"] = reply })
        }
        return "Die KI hat in $MAX_ROUNDS Runden keine Lösung gefunden. Es wurde nichts geändert."
    }

    // ---- What the user sees ----

    private fun statusText(): String {
        val out = StringBuilder()
        try {
            out.append("Wege: ").append(ExtractionLab.plan().joinToString(" → ") { it.name })
            val grades = LabBrain.routeStats(Lab.localEvents()).entries
                .sortedByDescending { it.value.grade }
                .joinToString(" · ") { String.format(Locale.GERMANY, "%s %.2f (%d)", it.key, it.value.grade, it.value.n) }
            if (grades.isNotEmpty()) {
                out.append("\nNoten (Versuche): ").append(grades)
            }
            out.append("\nEinstellung: ").append(ExtractionLab.getConfigVersion())
            out.append("\nMitschrift: ").append(Lab.localCount()).append(" Einträge, bleibt auf diesem Gerät")
            out.append("\nKI: ")
            out.append(
                when {
                    !hasKey() -> "aus (kein Schlüssel)"
                    limit() <= 0 -> "aus (Monatslimit 0)"
                    else -> "bereit, diesen Monat " + money(spentThisMonth()) + " von " + money(limit()) + " verbraucht"
                }
            )
            val last = prefs.getString("last_ai_text", "") ?: ""
            if (last.isNotEmpty()) {
                out.append("\n\nLetzte Auswertung – ").append(last)
            }
        } catch (t: Throwable) {
            out.append("\n(Stand nicht lesbar)")
        }
        return out.toString()
    }

    private fun message(activity: Activity, title: String, text: String) {
        main.post {
            try {
                if (!activity.isFinishing) {
                    AlertDialog.Builder(activity).setTitle(title).setMessage(text.take(6000))
                        .setPositiveButton("OK", null).show()
                } else {
                    Toast.makeText(app, text.take(200), Toast.LENGTH_LONG).show()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "could not show a message")
            }
        }
    }

    @JvmStatic
    fun showDialog(activity: Activity) {
        Thread({
            val status = statusText()
            main.post {
                try {
                    if (!activity.isFinishing) {
                        buildDialog(activity, status)
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "dialog failed", t)
                }
            }
        }, "lab-local-status").start()
    }

    private fun buildDialog(activity: Activity, status: String) {
        val pad = (16 * activity.resources.displayMetrics.density).toInt()
        val box = LinearLayout(activity)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(pad, pad / 2, pad, 0)

        fun label(text: String, heading: Boolean = false): TextView {
            val view = TextView(activity)
            view.text = text
            if (heading) {
                view.setTypeface(view.typeface, Typeface.BOLD)
                view.setPadding(0, pad, 0, pad / 4)
            }
            box.addView(view)
            return view
        }

        fun button(text: String, action: () -> Unit) {
            val view = Button(activity)
            view.text = text
            view.isAllCaps = false
            view.setOnClickListener { action() }
            box.addView(view)
        }

        label(status)

        label("Selbstlernen (kostenlos, ohne KI)", true)
        val explore = CheckBox(activity)
        explore.text = "Andere Wege ab und zu zum Vergleich ausprobieren (etwas Datenvolumen)"
        explore.isChecked = prefs.getBoolean("explore", true)
        box.addView(explore)

        label("KI mit eigenem Claude-Schlüssel (freiwillig)", true)
        val canStore = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
        val keyField = EditText(activity)
        keyField.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        keyField.setSingleLine()
        keyField.hint = when {
            !canStore -> "braucht Android 6 oder neuer"
            hasKey() -> "gespeichert – leer lassen zum Behalten"
            else -> "Schlüssel einfügen (sk-ant-…)"
        }
        keyField.isEnabled = canStore
        box.addView(keyField)

        val models = LabBrain.MODELS
        val spinner = Spinner(activity)
        spinner.adapter = ArrayAdapter(
            activity, android.R.layout.simple_spinner_dropdown_item, models.map { it[1].toString() }
        )
        spinner.setSelection(models.indexOfFirst { it[0] == model() }.coerceAtLeast(0))
        box.addView(spinner)

        val limitLabel = label("")
        val seek = SeekBar(activity)
        seek.max = 40
        seek.progress = prefs.getInt("limit_half_dollars", 0).coerceIn(0, 40)
        fun showLimit() {
            limitLabel.text = if (seek.progress == 0) "Monatslimit: 0 $ – die KI ist aus" else
                "Monatslimit: höchstens " + money(seek.progress / 2.0) + " im Monat"
        }
        showLimit()
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) = showLimit()
            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        })
        box.addView(seek)

        val auto = CheckBox(activity)
        auto.text = "Bei Problemen von selbst auswerten (höchstens einmal am Tag)"
        auto.isChecked = prefs.getBoolean("auto", true)
        box.addView(auto)

        fun save(): Boolean {
            prefs.edit()
                .putBoolean("explore", explore.isChecked)
                .putBoolean("auto", auto.isChecked)
                .putInt("limit_half_dollars", seek.progress)
                .putString("model", models[spinner.selectedItemPosition.coerceIn(0, models.size - 1)][0].toString())
                .apply()
            val entered = keyField.text.toString().trim()
            if (entered.isNotEmpty()) {
                if (entered.length < 20 || entered.any { it.isWhitespace() }) {
                    Toast.makeText(activity, "Das sieht nicht nach einem Schlüssel aus – nicht gespeichert.", Toast.LENGTH_LONG).show()
                    return false
                }
                if (!saveKey(entered)) {
                    Toast.makeText(activity, "Der Schlüssel ließ sich auf diesem Gerät nicht sicher speichern.", Toast.LENGTH_LONG).show()
                    return false
                }
                keyField.setText("")
                keyField.hint = "gespeichert – leer lassen zum Behalten"
            }
            io.execute { learn() }
            return true
        }

        button("Jetzt mit KI auswerten") {
            if (save()) {
                if (!hasKey() || limit() <= 0) {
                    Toast.makeText(activity, "Dafür braucht es einen Schlüssel und ein Monatslimit über 0.", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(activity, "Die KI wertet aus – das Ergebnis erscheint gleich.", Toast.LENGTH_LONG).show()
                    runAi({ result -> message(activity, "Auswertung", result) }) {
                        evaluate(LabBrain.need(Lab.localEvents(), System.currentTimeMillis()))
                    }
                }
            }
        }
        button("Wartungsmodus (KI testet an diesem Handy)") {
            if (save()) {
                LabMaintenance.ask(activity)
            }
        }
        button("Was geht dabei hinaus?") {
            Thread({
                val shown = try {
                    JsonWriter.indent("  ").string().value(outgoing()).done()
                } catch (t: Throwable) {
                    "(nicht lesbar)"
                }
                message(
                    activity, "Was hinausgeht",
                    "Ohne KI spricht die App nur mit YouTube. Sonst verlässt nichts das Gerät.\n\n" +
                        "Mit KI geht an Anthropic (api.anthropic.com), über deinen eigenen Schlüssel: " +
                        "Zahlen je Weg (Versuche, Erfolge, Dauer, Fehlerarten), die Netzart (WLAN oder " +
                        "mobil) und die Liste der Wege.\n\n" +
                        "Nicht hinaus gehen: Videos, Titel, Suchen, Abos, Verlauf, Gerätekennung. Im " +
                        "Wartungsmodus heißen die betroffenen Videos für die KI nur V1, V2.\n\n" +
                        "Für eine Auswertung holt die App außerdem eine öffentliche Datei von GitHub " +
                        "(Liste bekannter Clients), ohne dabei etwas zu senden.\n\n" +
                        "Genau das würde jetzt gesendet:\n" + shown
                )
            }, "lab-local-preview").start()
        }
        if (LabFiles.read(beforeFile).isNotEmpty()) {
            button("Letzte Änderung der KI zurücknehmen") {
                io.execute {
                    val done = undo("Vom Nutzer zurückgenommen.")
                    main.post {
                        Toast.makeText(activity, if (done) "Zurückgenommen." else "Es gibt nichts zurückzunehmen.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        if (hasKey()) {
            button("Schlüssel von diesem Gerät löschen") {
                deleteKey()
                keyField.hint = "Schlüssel einfügen (sk-ant-…)"
                Toast.makeText(activity, "Schlüssel gelöscht.", Toast.LENGTH_LONG).show()
            }
        }

        val scroll = ScrollView(activity)
        scroll.addView(box)
        AlertDialog.Builder(activity)
            .setTitle("Lab")
            .setView(scroll)
            .setPositiveButton("Speichern") { _, _ -> save() }
            .setNegativeButton("Schließen", null)
            .show()
    }
}
