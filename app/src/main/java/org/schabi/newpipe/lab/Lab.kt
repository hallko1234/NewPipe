package org.schabi.newpipe.lab

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import com.grack.nanojson.JsonWriter
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.BuildConfig
import org.schabi.newpipe.extractor.services.youtube.ExtractionLab
import org.schabi.newpipe.util.InfoCache

/**
 * App side of NewPipe Lab: keeps what the extractor records, sends it to the hub, takes over
 * the learned settings and new extractor modules, and offers the "report a problem" action.
 */
object Lab {
    private const val TAG = "NewPipeLab"
    // Own server and its access word: only in private builds, empty otherwise (see build file)
    private val HUB: String = BuildConfig.LAB_HUB
    private val TOKEN: String = BuildConfig.LAB_TOKEN

    val context: Context get() = app

    /** Fetches settings and module from the hub now (e.g. after maintenance changed them). */
    fun syncNow() {
        io.execute { syncWithHub() }
    }

    /** Whether this build has a server of its own. Without one, nothing leaves the phone. */
    val hasHub: Boolean get() = HUB.isNotEmpty()

    /** Counts the lab builds of the app, so that the hub can say when there is a newer one. */
    const val LAB_BUILD = 9

    private const val CONFIG_FILE = "config.json"
    private const val QUEUE_FILE = "queue.jsonl"
    private const val FLUSH_AT = 25
    private const val MAX_QUEUE = 3000

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val queue = ArrayList<String>()
    private val routeOfVideo = ConcurrentHashMap<String, String>()
    private val playbackReported = ConcurrentHashMap<String, Boolean>()
    private val playbackStarted = ConcurrentHashMap<String, Boolean>()
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
    private lateinit var app: Application
    private var startedActivities = 0

    /** Whether the hub wants real video IDs from this device (only the owner's devices). */
    @Volatile
    private var fullIds = false

    @Volatile
    private var newerBuildOnHub = 0

    val labDir: File get() = File(File(app.applicationInfo.dataDir, "files"), "lab")
    private val deviceName: String get() = Build.MANUFACTURER + " " + Build.MODEL +
        " / Android " + Build.VERSION.RELEASE

    private val deviceId: String by lazy {
        val file = File(labDir, "device_id")
        var id = LabFiles.read(file)
        if (id.isEmpty()) {
            id = UUID.randomUUID().toString()
            LabFiles.write(file, id)
        }
        id
    }

    @JvmStatic
    fun init(application: Application) {
        app = application
        try {
            loadQueue()
            // Settings learned so far apply right away, before the network answers
            val cached = LabFiles.read(File(labDir, CONFIG_FILE))
            if (cached.isNotEmpty()) {
                applyConfig(cached)
            } else {
                // First start, or a build without a server: the settings built into the app
                try {
                    applyConfig(application.assets.open("lab/config.json").bufferedReader().readText())
                } catch (e: Exception) {
                    Log.i(TAG, "no built-in settings")
                }
            }
            LabUi.installBundled(application)
            ExtractionLab.setSink { event -> onExtractorEvent(event) }
            ExtractionLab.setHost(LabHost(application, File(labDir, "module_store.json")))
            LabModules.loadActiveAtStart(application)
            LabResearch.init(application)
            if (!hasHub) {
                LabLocal.init(application)
            }

            record(event("start").also { it["build"] = LAB_BUILD })

            application.registerActivityLifecycleCallbacks(object :
                Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    startedActivities++
                }

                override fun onActivityStopped(activity: Activity) {
                    startedActivities--
                    if (startedActivities <= 0) {
                        startedActivities = 0
                        // The app left the screen: the session is over, let the hub evaluate
                        flush(sessionEnd = true)
                    }
                }

                override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
                override fun onActivityResumed(activity: Activity) {
                    LabMaintenance.setActivity(activity)
                }

                override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
                    applyFontSize(activity)
                }
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            })

            io.execute { syncWithHub() }
        } catch (t: Throwable) {
            Log.e(TAG, "Lab init failed, app continues without it", t)
        }
    }

    /** The font size chosen in the settings, on top of the phone's own setting. */
    private fun applyFontSize(activity: Activity) {
        try {
            val percent = androidx.preference.PreferenceManager
                .getDefaultSharedPreferences(activity).getInt("lab_font_scale", 100)
            val wanted = android.content.res.Resources.getSystem().configuration.fontScale *
                percent.coerceIn(80, 160) / 100f
            val resources = activity.resources
            if (kotlin.math.abs(resources.configuration.fontScale - wanted) > 0.01f) {
                val config = android.content.res.Configuration(resources.configuration)
                config.fontScale = wanted
                @Suppress("DEPRECATION")
                resources.updateConfiguration(config, resources.displayMetrics)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "font size could not be applied", t)
        }
    }

    /**
     * How long the picture took to come back after the screen was turned or resized, and
     * whether playback stalled meanwhile.
     */
    @JvmStatic
    fun surfaceReady(ms: Long, height: Int, gapMs: Long, state: Int, stalled: Boolean) {
        record(
            event("surface_ready")
                .also { it["ms"] = ms }
                .also { it["height"] = height }
                // how long there was no picture area at all (the screen being rebuilt)
                .also { it["gap"] = gapMs }
                .also { it["state"] = state }
                .also { it["stalled"] = stalled }
                .also { it["join"] = videoJoinMs() }
                .also { it["net"] = ExtractionLab.getHost().network() }
        )
    }

    /**
     * How long the player may wait before it shows a picture out of turn after the picture
     * area changed. The player's own default is 5000; the settings can name another value.
     */
    @JvmStatic
    fun videoJoinMs(): Long = try {
        // without a value from the settings the player's own default stays in place
        ExtractionLab.getConfigJson().getInt("videoJoinMs", 5000).coerceIn(0, 5000).toLong()
    } catch (t: Throwable) {
        5000L
    }

    // ---- Recording ----

    fun event(type: String): JsonObject {
        val event = JsonObject()
        event["type"] = type
        event["ts"] = System.currentTimeMillis()
        event["extractor"] = ExtractionLab.getVersion()
        event["config"] = ExtractionLab.getConfigVersion()
        return event
    }

    private fun onExtractorEvent(event: JsonObject) {
        if (event.getString("type") == "attempt" && event.getBoolean("ok") &&
            !event.getBoolean("exploration") && event.getString("tag") == null
        ) {
            val video = event.getString("video")
            if (video != null) {
                routeOfVideo[video] = event.getString("route", "?")
                playbackReported.remove(video)
            }
        }
        if (event.getString("type") == "module_broken") {
            // The extractor already went back to the built-in module for now; make that stick
            LabModules.deactivate(markBad = true)
        }
        record(event)
    }

    /**
     * Stores one entry: in memory and right away in a file, so that nothing is lost when
     * Android ends the app before the next upload.
     */
    fun record(event: JsonObject) {
        try {
            val video = event.getString("video")
            if (video != null && !fullIds) {
                event["video"] = "h:" + sha256((deviceId + video).toByteArray()).take(12)
            }
            val line = JsonWriter.string(event)
            val size: Int
            synchronized(queue) {
                if (queue.size >= MAX_QUEUE) {
                    queue.removeAt(0)
                }
                queue.add(line)
                size = queue.size
                try {
                    labDir.mkdirs()
                    File(labDir, QUEUE_FILE).appendText(line + "\n")
                } catch (ignored: Exception) {
                }
            }
            if (size >= FLUSH_AT) {
                flush(sessionEnd = false)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "record failed", t)
        }
    }

    /** The record as it is kept on the phone, oldest first. For builds without a server. */
    fun localEvents(): List<JsonObject> {
        val lines: List<String>
        synchronized(queue) { lines = ArrayList(queue) }
        val out = ArrayList<JsonObject>(lines.size)
        for (line in lines) {
            try {
                out.add(JsonParser.`object`().from(line))
            } catch (e: Exception) {
                // a damaged line is simply left out
            }
        }
        return out
    }

    fun localCount(): Int = synchronized(queue) { queue.size }

    /** Cuts the record file down to what is kept in memory, so that it cannot grow for ever. */
    fun compactQueue() {
        synchronized(queue) {
            try {
                File(labDir, QUEUE_FILE).writeText(
                    if (queue.isEmpty()) "" else queue.joinToString("\n") + "\n"
                )
            } catch (ignored: Exception) {
            }
        }
    }

    /** Puts settings worked out on the phone into use and keeps them for the next start. */
    fun applyLocalConfig(text: String): Boolean {
        if (applyConfig(text) == null) {
            return false
        }
        LabFiles.write(File(labDir, CONFIG_FILE), text)
        return true
    }

    private fun loadQueue() {
        try {
            val file = File(labDir, QUEUE_FILE)
            if (file.isFile) {
                synchronized(queue) {
                    queue.addAll(file.readLines().filter { it.startsWith("{") }.takeLast(MAX_QUEUE))
                }
            }
        } catch (ignored: Exception) {
        }
    }

    /**
     * The player really started to play this video: the route did not only load, it works.
     *
     * @param nextUrl the video which is next in the queue, if any, for modules which prepare it
     */
    @JvmStatic
    fun playbackStarted(videoId: String?) {
        if (videoId == null || playbackStarted.put(videoId, true) != null) {
            return
        }
        record(
            event("playback_start")
                .also { it["route"] = routeOfVideo[videoId] }
                .also { it["video"] = videoId }
        )
    }

    /** The video is loaded to its end while it plays: a good moment for research. */
    @JvmStatic
    fun videoLoaded(videoId: String?) {
        LabResearch.maybeRun(videoId)
    }

    /**
     * A route only counts as "plays" once a video ran for a minute or to its end: some
     * addresses start fine and are refused after about a minute.
     */
    @JvmStatic
    fun playbackOk(videoId: String?, nextUrl: String?) {
        LabResearch.maybeRun(videoId)
        if (videoId == null || playbackReported.put(videoId, true) != null) {
            return
        }
        val route = routeOfVideo[videoId]
        record(
            event("playback_ok")
                .also { it["route"] = route }
                .also { it["video"] = videoId }
        )
        ExtractionLab.callModule("played", videoId, route ?: "", nextUrl ?: "")
    }

    /**
     * A video stopped with a playback error. Records it and asks the module whether fetching
     * the video again is worth a try; if so, the kept copy of its data is thrown away so that
     * the player really gets fresh addresses.
     *
     * @return whether the player should reload the video instead of giving up on it
     */
    @JvmStatic
    fun playbackError(
        videoId: String?,
        serviceId: Int,
        url: String?,
        errorCode: Int,
        errorName: String?,
        message: String?,
        positionMs: Long,
        bufferedMs: Long,
        playedMs: Int,
        sinceSeekMs: Long,
        httpCode: Int,
        request: String?
    ): Boolean {
        return try {
            val route = videoId?.let { routeOfVideo[it] }
            if (videoId != null) {
                playbackReported[videoId] = true
            }
            val heal = videoId != null && url != null &&
                ExtractionLab.callModule("heal", videoId, route ?: "", errorCode, errorName ?: "") == true
            if (heal) {
                InfoCache.getInstance().removeInfo(serviceId, url!!, InfoCache.Type.STREAM)
            }
            record(
                event("playback_error")
                    .also { it["route"] = route }
                    .also { it["code"] = errorCode }
                    .also { it["error"] = errorName }
                    .also { it["message"] = message?.take(400) }
                    .also { it["heal"] = heal }
                    .also { it["pos"] = positionMs }
                    .also { it["buffered"] = bufferedMs }
                    .also { it["played"] = playedMs }
                    .also { it["sinceSeek"] = sinceSeekMs }
                    .also { it["http"] = httpCode }
                    .also { it["request"] = request?.take(200) }
                    .also { it["net"] = ExtractionLab.getHost().network() }
                    .also { it["video"] = videoId }
            )
            // Errors go to the hub at once, not with the next batch
            flush(sessionEnd = false)
            LabMaintenance.noteError(
                JsonObject().also {
                    it["ts"] = System.currentTimeMillis()
                    it["video"] = videoId
                    it["route"] = route
                    it["error"] = errorName
                    it["http"] = httpCode
                    it["pos"] = positionMs
                    it["buffered"] = bufferedMs
                    it["played"] = playedMs
                    it["sinceSeek"] = sinceSeekMs
                    it["request"] = request?.take(200)
                    it["healed"] = heal
                }
            )
            heal
        } catch (t: Throwable) {
            Log.w(TAG, "playbackError failed", t)
            false
        }
    }

    /** A web screen could not play a video it got streams for. */
    @JvmStatic
    fun webPlaybackError(videoId: String?, message: String?) {
        if (videoId != null) {
            playbackReported[videoId] = true
        }
        record(
            event("playback_error")
                .also { it["route"] = videoId?.let { id -> routeOfVideo[id] } }
                .also { it["error"] = "WEB_SCREEN" }
                .also { it["message"] = message?.take(400) }
                .also { it["video"] = videoId }
        )
    }

    fun routeOf(videoId: String?): String? = videoId?.let { routeOfVideo[it] }

    /** A web screen ran into an error: goes into the record like everything else. */
    @JvmStatic
    fun uiError(where: String?, message: String?) {
        record(
            event("ui_error")
                .also { it["where"] = where?.take(200) }
                .also { it["message"] = message?.take(400) }
        )
    }

    /** A web screen reports something it observed (e.g. whether its self-healing worked). */
    @JvmStatic
    fun uiEvent(type: String?, data: JsonObject?) {
        val name = (type ?: "").filter { it in 'a'..'z' || it == '_' }.take(24)
        if (name.isEmpty()) {
            return
        }
        val event = event("ui_$name")
        var fields = 0
        for ((key, value) in data ?: JsonObject()) {
            if (fields >= 12 || key.length > 24 || key in setOf("type", "ts", "device", "app")) {
                continue
            }
            when (value) {
                is String -> event[key] = value.take(200)
                is Number, is Boolean -> event[key] = value
                else -> continue
            }
            fields++
        }
        record(event)
    }

    // ---- Hub ----

    private fun flush(sessionEnd: Boolean) {
        if (!hasHub) {
            // No server: the record stays on the phone and the phone learns from it itself
            if (sessionEnd) {
                ExtractionLab.callModule("sessionEnd")
                LabLocal.onSessionEnd()
            }
            return
        }
        io.execute {
            try {
                val batch: List<String>
                synchronized(queue) { batch = ArrayList(queue) }
                if (batch.isEmpty() && !sessionEnd) {
                    return@execute
                }
                val body = "{\"device\":" + quote(deviceName) + ",\"app\":" +
                    quote(BuildConfig.VERSION_NAME + "-lab" + LAB_BUILD) + ",\"sessionEnd\":" +
                    sessionEnd + ",\"events\":[" + batch.joinToString(",") + "]}"
                if (hubPost("/events", body) != null) {
                    synchronized(queue) {
                        repeat(minOf(batch.size, queue.size)) { queue.removeAt(0) }
                        try {
                            File(labDir, QUEUE_FILE).writeText(
                                if (queue.isEmpty()) "" else queue.joinToString("\n") + "\n"
                            )
                        } catch (ignored: Exception) {
                        }
                    }
                    if (sessionEnd) {
                        ExtractionLab.callModule("sessionEnd")
                        // The hub just evaluated the session: take over what it learned
                        syncWithHub()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "flush failed", t)
            }
        }
    }

    private fun applyConfig(text: String): JsonObject? {
        val config = try {
            JsonParser.`object`().from(text)
        } catch (e: Exception) {
            return null
        }
        if (!ExtractionLab.applyConfig(text)) {
            return null
        }
        fullIds = config.getBoolean("fullIds", false)
        newerBuildOnHub = config.getObject("apk").getInt("build", 0)
        LabResearch.configure(config)
        return config
    }

    /**
     * Fetches the settings and looks at the module the hub offers. Runs on the io thread.
     *
     * @return what happened with the offered module, see [LabModules.consider]
     */
    private fun syncWithHub(): String {
        val text = hubGet("/config") ?: return "hub"
        val config = applyConfig(text) ?: return "config"
        LabFiles.write(File(labDir, CONFIG_FILE), text)
        return LabModules.consider(app, config.getObject("module"), config.getObject("tests"))
    }

    private fun request(path: String): Request.Builder =
        Request.Builder().url(HUB + path)
            .header("X-Lab-Token", TOKEN)
            .header("X-Lab-Device", deviceId)

    fun hubGet(path: String): String? = if (!hasHub) null else try {
        client.newCall(request(path).build()).execute().use { response ->
            if (response.isSuccessful) response.body.string() else null
        }
    } catch (e: Exception) {
        null
    }

    fun hubGetBytes(path: String): ByteArray? = if (!hasHub) null else try {
        client.newCall(request(path).build()).execute().use { response ->
            if (response.isSuccessful) response.body.bytes() else null
        }
    } catch (e: Exception) {
        null
    }

    fun hubPost(path: String, json: String): String? = if (!hasHub) null else try {
        val body = json.toRequestBody("application/json".toMediaType())
        client.newCall(request(path).post(body).build()).execute().use { response ->
            if (response.isSuccessful) response.body.string() else null
        }
    } catch (e: Exception) {
        null
    }

    private fun quote(text: String): String = JsonWriter.string(text)

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    // ---- User actions ----

    private fun moduleMessage(outcome: String): String = when (outcome) {
        "activated" -> "Neues Modul geprüft und aktiv: " + ExtractionLab.getVersion()
        "rejected" -> "Neues Modul hat die Probe nicht bestanden – das alte bleibt aktiv"
        "postponed" -> "Probe nicht möglich (kein Testvideo lädt) – später noch einmal"
        "invalid" -> "Angebotenes Modul ist ungültig (Signatur oder Datei) – nicht geladen"
        "hub", "config" -> "Server nicht erreichbar"
        else -> "Kein neues Modul vorhanden. Aktiv: " + ExtractionLab.getVersion()
    }

    /**
     * The "report a problem" button: sends everything known about the last attempts to the hub,
     * then looks for a new module.
     */
    @JvmStatic
    @JvmOverloads
    fun report(context: Context, note: String? = null) {
        val appContext = context.applicationContext
        if (!hasHub) {
            toast(appContext, "Diese Fassung meldet nichts nach außen. Bei wiederholten Fehlern hilft der Wartungsmodus im Menü „Lab“.")
            return
        }
        toast(appContext, "Fehler wird gemeldet …")
        io.execute {
            val report = JsonObject()
            report["note"] = note ?: ""
            report["device"] = deviceName
            report["deviceId"] = deviceId
            report["app"] = BuildConfig.VERSION_NAME + "-lab" + LAB_BUILD
            report["extractor"] = ExtractionLab.getVersion()
            report["host"] = ExtractionLab.getHostVersion()
            report["config"] = ExtractionLab.getConfigVersion()
            report["events"] = ExtractionLab.recentEvents()
            report["logcat"] = logcat()
            val sent = hubPost("/report", JsonWriter.string(report)) != null
            flush(sessionEnd = false)
            val outcome = if (sent) syncWithHub() else "hub"
            toast(
                appContext,
                if (sent) "Gemeldet. " + moduleMessage(outcome)
                else "Melden fehlgeschlagen – Server nicht erreichbar"
            )
        }
    }

    @JvmStatic
    fun checkForUpdate(context: Context) {
        val appContext = context.applicationContext
        toast(appContext, "Suche neues Modul …")
        io.execute { toast(appContext, moduleMessage(syncWithHub())) }
    }

    /** Switches the loaded module off and goes back to the one built into the app. */
    @JvmStatic
    fun useBuiltIn(context: Context) {
        LabModules.deactivate(markBad = true)
        toast(context.applicationContext, "Eingebautes Modul aktiv")
    }

    @JvmStatic
    fun showDialog(activity: Activity) {
        if (!hasHub) {
            LabLocal.showDialog(activity)
            return
        }
        val message = "Modul: " + ExtractionLab.getVersion() + " (" + LabModules.state + ")" +
            "\nEinstellung: " + ExtractionLab.getConfigVersion() +
            "\nWege: " + ExtractionLab.plan().joinToString(" → ") { it.name } +
            "\nMitschrift wartet: " + synchronized(queue) { queue.size } + " Einträge" +
            "\nApp-Fassung: " + LAB_BUILD +
            if (newerBuildOnHub > LAB_BUILD) " – neuere Fassung $newerBuildOnHub liegt am Hub" else ""
        val builder = AlertDialog.Builder(activity)
            .setTitle("Lab")
            .setMessage(message)
            .setPositiveButton("Fehler melden") { _, _ -> report(activity) }
            .setNegativeButton("Wartungsmodus") { _, _ -> LabMaintenance.ask(activity) }
        if (newerBuildOnHub > LAB_BUILD) {
            builder.setNeutralButton("Neue App laden") { _, _ -> openApkDownload(activity) }
        } else {
            builder.setNeutralButton("Modul suchen") { _, _ -> checkForUpdate(activity) }
        }
        builder.show()
    }

    /** Tells once per build that the hub has a newer app, with the way to get it. */
    @JvmStatic
    fun offerNewerBuildOnce(activity: Activity) {
        try {
            val offered = newerBuildOnHub
            if (offered <= LAB_BUILD) {
                return
            }
            val marker = File(labDir, "build_offered")
            if (LabFiles.read(marker) == offered.toString()) {
                return
            }
            LabFiles.write(marker, offered.toString())
            AlertDialog.Builder(activity)
                .setTitle("Neue App-Fassung liegt bereit")
                .setMessage("Fassung $offered liegt bereit. Herunterladen und danach auf „Installieren“ tippen – Abos und Verlauf bleiben erhalten.")
                .setPositiveButton("Herunterladen") { _, _ -> openApkDownload(activity) }
                .setNegativeButton("Später", null)
                .show()
        } catch (t: Throwable) {
            Log.w(TAG, "build hint failed", t)
        }
    }

    private fun openApkDownload(activity: Activity) {
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$HUB/NewPipeLab.apk")))
        } catch (t: Throwable) {
            toast(activity.applicationContext, "Kein Browser zum Herunterladen gefunden")
        }
    }

    /**
     * Since Android 12 an app only gets web links if the user assigns them in the system
     * settings. Asks once and leads to the right screen.
     */
    @JvmStatic
    fun offerYoutubeLinksOnce(activity: Activity) {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                return
            }
            val marker = File(labDir, "links_asked")
            if (marker.exists()) {
                return
            }
            LabFiles.write(marker, "1")
            AlertDialog.Builder(activity)
                .setTitle("YouTube-Links hier öffnen?")
                .setMessage(
                    "Damit YouTube-Links direkt in dieser App aufgehen: im nächsten Bild " +
                        "„Unterstützte Links öffnen“ einschalten, dann „Link hinzufügen“ und " +
                        "alle YouTube-Adressen anhaken."
                )
                .setPositiveButton("Einstellungen öffnen") { _, _ -> openLinkSettings(activity) }
                .setNegativeButton("Später", null)
                .show()
        } catch (t: Throwable) {
            Log.w(TAG, "link hint failed", t)
        }
    }

    private fun openLinkSettings(activity: Activity) {
        try {
            activity.startActivity(
                Intent(
                    Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS,
                    Uri.parse("package:" + activity.packageName)
                )
            )
        } catch (t: Throwable) {
            toast(activity.applicationContext, "Einstellungen ließen sich nicht öffnen")
        }
    }

    private fun toast(context: Context, text: String) {
        main.post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
    }

    private fun logcat(): String = try {
        val process = ProcessBuilder("logcat", "-d", "-t", "600", "*:I")
            .redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        process.destroy()
        text.takeLast(120_000)
    } catch (t: Throwable) {
        "logcat not available: $t"
    }
}
