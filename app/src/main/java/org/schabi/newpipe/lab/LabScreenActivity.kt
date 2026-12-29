package org.schabi.newpipe.lab

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewAssetLoader
import com.grack.nanojson.JsonArray
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import com.grack.nanojson.JsonWriter
import java.io.File
import java.util.concurrent.Executors
import org.schabi.newpipe.MainActivity
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.kiosk.KioskInfo
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.services.youtube.ExtractionLab
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.VideoStream
import org.schabi.newpipe.util.NavigationHelper

/**
 * Shows the live web screens. Everything that must keep working even when a web screen is
 * broken lives here in native code: the bar with "save", "states" and the way back to the
 * classic NewPipe, the sync with the hub and the fallback to the last saved state.
 */
class LabScreenActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private lateinit var status: TextView
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val work = Executors.newFixedThreadPool(3)
    private var visible = false
    private var usingFallback = false
    private var pageLoaded = false

    private val poll = object : Runnable {
        override fun run() {
            if (!visible) {
                return
            }
            io.execute {
                val changed = try {
                    LabUi.sync(applicationContext)
                } catch (t: Throwable) {
                    Log.w(TAG, "sync failed", t)
                    null
                }
                main.post {
                    if (changed != null && !isFinishing) {
                        usingFallback = false
                        status.text = "Stand $changed"
                        webView.reload()
                    }
                    if (visible) {
                        main.postDelayed(this, POLL_MS)
                    }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.rgb(24, 24, 24))
        }
        status = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            textSize = 11f
            setPadding(16, 0, 8, 0)
            text = "Stand " + LabUi.localVersion(context).ifEmpty { "–" }
        }
        bar.addView(status, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        bar.addView(barButton("Speichern") { askSave() })
        bar.addView(barButton("Stände") { showStates() })
        bar.addView(barButton("NewPipe") { openClassic() })
        root.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        webView = WebView(this)
        root.addView(webView, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)

        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.mediaPlaybackRequiresUserGesture = false
        // The screens come through the asset loader; nothing in here may read files directly
        webView.settings.allowFileAccess = false
        webView.settings.allowContentAccess = false
        webView.setBackgroundColor(Color.BLACK)
        webView.addJavascriptInterface(Bridge(), "MotorNative")
        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    Lab.uiError(message.sourceId() + ":" + message.lineNumber(), message.message())
                }
                return super.onConsoleMessage(message)
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? = assetLoader().shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean = request.url.host != HOST

            override fun onPageFinished(view: WebView, url: String) {
                // A web screen says "ready" itself; if it does not, the fallback takes over
                main.postDelayed({ checkLoaded() }, READY_TIMEOUT_MS)
            }
        }

        if (File(LabUi.liveDir(this), "index.html").isFile) {
            load()
        } else {
            status.text = "Lade Oberfläche vom Hub …"
            io.execute {
                val version = LabUi.sync(applicationContext)
                main.post {
                    if (version != null) {
                        status.text = "Stand $version"
                        load()
                    } else {
                        status.text = "Hub nicht erreichbar – keine Oberfläche vorhanden"
                    }
                }
            }
        }
    }

    private fun barButton(label: String, action: () -> Unit): Button =
        Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = label
            textSize = 12f
            setTextColor(Color.WHITE)
            minWidth = 0
            minimumWidth = 0
            setPadding(20, 0, 20, 0)
            setOnClickListener { action() }
        }

    private fun assetLoader(): WebViewAssetLoader {
        val dir = if (usingFallback) LabUi.savedDir(this) else LabUi.liveDir(this)
        return WebViewAssetLoader.Builder()
            .addPathHandler("/ui/", WebViewAssetLoader.InternalStoragePathHandler(this, dir))
            .build()
    }

    private fun load() {
        pageLoaded = false
        val screen = intent.getStringExtra(EXTRA_SCREEN) ?: ""
        webView.loadUrl("https://$HOST/ui/index.html" + if (screen.isEmpty()) "" else "#$screen")
    }

    private fun checkLoaded() {
        if (pageLoaded || usingFallback || isFinishing) {
            return
        }
        if (File(LabUi.savedDir(this), "index.html").isFile) {
            usingFallback = true
            status.text = "Arbeitsstand lädt nicht – zeige letzten gespeicherten Stand"
            Lab.uiError("fallback", "working state did not report ready")
            load()
        } else {
            status.text = "Arbeitsstand lädt nicht – kein gespeicherter Stand vorhanden"
        }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        main.post(poll)
    }

    override fun onStop() {
        visible = false
        main.removeCallbacks(poll)
        super.onStop()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private fun openClassic() {
        startActivity(
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        )
    }

    // ---- Saved states ----

    private fun askSave() {
        val input = EditText(this).apply { hint = "Name (frei wählbar)" }
        AlertDialog.Builder(this)
            .setTitle("Stand der Oberfläche speichern")
            .setView(input)
            .setPositiveButton("Speichern") { _, _ -> save(input.text.toString()) }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun save(name: String) {
        io.execute {
            val body = JsonObject()
            body["name"] = name
            val answer = Lab.hubPost("/ui/save", JsonWriter.string(body))
            if (answer != null) {
                LabUi.keepAsFallback(applicationContext)
            }
            toast(if (answer != null) "Stand gespeichert" else "Speichern fehlgeschlagen – Hub nicht erreichbar")
        }
    }

    private fun showStates() {
        io.execute {
            val text = Lab.hubGet("/ui/saves")
            val saves = try {
                JsonParser.array().from(text ?: "[]")
            } catch (e: Exception) {
                JsonArray()
            }
            main.post {
                if (text == null) {
                    toast("Hub nicht erreichbar")
                    return@post
                }
                if (saves.isEmpty()) {
                    toast("Noch kein Stand gespeichert")
                    return@post
                }
                val labels = saves.map {
                    val save = it as JsonObject
                    save.getString("time", "") + "  " + save.getString("name", "")
                }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Gespeicherten Stand zurückholen")
                    .setItems(labels) { _, index ->
                        restore((saves[index] as JsonObject).getString("id"))
                    }
                    .setNegativeButton("Abbrechen", null)
                    .show()
            }
        }
    }

    private fun restore(id: String?) {
        io.execute {
            val body = JsonObject()
            body["id"] = id
            val ok = Lab.hubPost("/ui/restore", JsonWriter.string(body)) != null
            toast(if (ok) "Stand wird zurückgeholt …" else "Zurückholen fehlgeschlagen")
            // The poll picks the restored state up like any other change
        }
    }

    private fun toast(text: String) {
        main.post { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }
    }

    // ---- Commands the web screens may give to NewPipe ----

    private inner class Bridge {
        /**
         * Runs one command. The answer comes back asynchronously through
         * `window.__motorAnswer(id, ok, json)`.
         */
        @JavascriptInterface
        fun call(id: String, command: String, argsJson: String) {
            work.execute {
                var ok = true
                val result: Any? = try {
                    val args = try {
                        JsonParser.`object`().from(argsJson)
                    } catch (e: Exception) {
                        JsonObject()
                    }
                    run(command, args)
                } catch (t: Throwable) {
                    ok = false
                    t.javaClass.simpleName + ": " + t.message
                }
                val json = JsonWriter.string(result)
                main.post {
                    if (!isFinishing) {
                        webView.evaluateJavascript(
                            "window.__motorAnswer && window.__motorAnswer(" +
                                JsonWriter.string(id) + "," + ok + "," + json + ")",
                            null
                        )
                    }
                }
            }
        }

        private fun run(command: String, args: JsonObject): Any? = when (command) {
            "ready" -> {
                pageLoaded = true
                null
            }
            "info" -> JsonObject().also {
                it["module"] = ExtractionLab.getVersion()
                it["uiVersion"] = LabUi.localVersion(applicationContext)
                it["fallback"] = usingFallback
                it["build"] = Lab.LAB_BUILD
                it["network"] = ExtractionLab.getHost().network()
            }
            "search" -> items(
                SearchInfo.getInfo(
                    ServiceList.YouTube,
                    ServiceList.YouTube.searchQHFactory.fromQuery(args.getString("query", ""))
                ).relatedItems
            )
            "trending" -> items(
                KioskInfo.getInfo(ServiceList.YouTube.kioskList.defaultKioskExtractor).relatedItems
            )
            "shortsFeed" -> parse(
                ExtractionLab.callModuleOrThrow("shortsFeed", args.getString("token", ""))
                    as? String ?: throw IllegalStateException("Das Modul kennt den Shorts-Feed nicht")
            )
            // Everything needed to play a video inside a web screen
            "streams" -> streams(args.getString("url") ?: throw IllegalArgumentException("url missing"))
            // A web screen played (or failed to play) a video: goes into the record like the
            // native player's result, so that routes are graded for this as well
            "played" -> {
                val id = args.getString("id")
                if (args.getBoolean("ok", true)) {
                    Lab.playbackOk(id, null)
                } else {
                    Lab.webPlaybackError(id, args.getString("message", ""))
                }
                null
            }
            // Any request to the module in use, so that new module abilities can be reached
            // from web screens without a new app
            "module" -> {
                val list = args.getArray("args").map { it ?: "" }.toTypedArray()
                val answer = ExtractionLab.callModuleOrThrow(args.getString("name", ""), *list)
                if (answer is String) parse(answer) else answer
            }
            "get" -> uiStore().getString(args.getString("key", ""))
            "put" -> {
                val store = uiStore()
                val key = args.getString("key", "")
                if (key.length in 1..80 && store.size < 100) {
                    store[key] = args.getString("value", "").take(4000)
                    LabFiles.write(File(Lab.labDir, UI_STORE), JsonWriter.string(store))
                }
                null
            }
            "open" -> {
                // Hands a YouTube address to NewPipe: video page with player, channel, playlist
                val url = args.getString("url") ?: throw IllegalArgumentException("url missing")
                val target = NavigationHelper.getIntentByLink(this@LabScreenActivity, url)
                main.post { startActivity(target) }
                null
            }
            "classic" -> {
                main.post { openClassic() }
                null
            }
            "report" -> {
                Lab.report(applicationContext, args.getString("note", ""))
                null
            }
            "event" -> {
                Lab.uiEvent(args.getString("type"), args.getObject("data"))
                null
            }
            else -> throw IllegalArgumentException("unknown command: $command")
        }

        private fun uiStore(): JsonObject = try {
            JsonParser.`object`().from(LabFiles.read(File(Lab.labDir, UI_STORE)))
        } catch (e: Exception) {
            JsonObject()
        }

        private fun streams(url: String): JsonObject {
            val info = StreamInfo.getInfo(NewPipe.getServiceByUrl(url), url)
            val o = JsonObject()
            o["id"] = info.id
            o["url"] = info.url
            o["title"] = info.name
            o["uploader"] = info.uploaderName
            o["uploaderUrl"] = info.uploaderUrl
            o["duration"] = info.duration
            o["views"] = info.viewCount
            o["likes"] = info.likeCount
            o["thumbnail"] = info.thumbnails.lastOrNull()?.url
            o["hls"] = info.hlsUrl
            o["route"] = Lab.routeOf(info.id)
            val muxed = JsonArray()
            for (stream in info.videoStreams) {
                if (stream.isUrl) {
                    muxed.add(video(stream))
                }
            }
            val videoOnly = JsonArray()
            for (stream in info.videoOnlyStreams) {
                if (stream.isUrl) {
                    videoOnly.add(video(stream))
                }
            }
            val audio = JsonArray()
            for (stream in info.audioStreams) {
                if (stream.isUrl) {
                    val a = JsonObject()
                    a["url"] = stream.content
                    a["bitrate"] = stream.averageBitrate
                    a["format"] = stream.format?.suffix
                    a["codec"] = stream.codec
                    audio.add(a)
                }
            }
            o["muxed"] = muxed
            o["video"] = videoOnly
            o["audio"] = audio
            return o
        }

        private fun video(stream: VideoStream): JsonObject {
            val v = JsonObject()
            v["url"] = stream.content
            v["height"] = stream.height
            v["width"] = stream.width
            v["fps"] = stream.fps
            v["format"] = stream.format?.suffix
            v["codec"] = stream.codec
            return v
        }

        private fun parse(text: String): Any? = try {
            JsonParser.any().from(text)
        } catch (e: Exception) {
            text
        }

        private fun items(list: List<InfoItem>): JsonArray {
            val array = JsonArray()
            for (item in list) {
                val o = JsonObject()
                o["type"] = item.infoType.name
                o["name"] = item.name
                o["url"] = item.url
                o["thumbnail"] = item.thumbnails.lastOrNull()?.url
                if (item is StreamInfoItem) {
                    o["uploader"] = item.uploaderName
                    o["duration"] = item.duration
                    o["views"] = item.viewCount
                    o["short"] = item.isShortFormContent
                }
                array.add(o)
            }
            return array
        }
    }

    companion object {
        private const val TAG = "NewPipeLabUi"
        private const val HOST = "appassets.androidplatform.net"
        private const val EXTRA_SCREEN = "screen"
        private const val UI_STORE = "ui_store.json"
        private const val POLL_MS = 3000L
        private const val READY_TIMEOUT_MS = 4000L

        @JvmStatic
        @JvmOverloads
        fun open(context: Context, screen: String = "") {
            context.startActivity(
                Intent(context, LabScreenActivity::class.java).putExtra(EXTRA_SCREEN, screen)
            )
        }
    }
}
