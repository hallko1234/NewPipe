package org.schabi.newpipe.lab

import android.annotation.SuppressLint
import android.app.Application
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.grack.nanojson.JsonArray
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import com.grack.nanojson.JsonWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import org.schabi.newpipe.extractor.services.youtube.ExtractionLab

/**
 * Research in the background: once a video plays, an invisible browser opens a YouTube page for
 * the same video (mobile page, normal page, embedded player, TV page and so on, one per pass)
 * and writes down how that page asks YouTube and what it gets back. Every pass also writes down
 * at least two possibilities to try next; the next pass takes the first of them.
 *
 * Nothing is played and nobody is signed in. Only YouTube addresses are opened. The full record
 * stays on the phone (at most 100 MB, oldest files go first); a short version goes to the hub.
 */
object LabResearch {
    private const val TAG = "NewPipeLabResearch"
    private const val DIR = "forschung"
    private const val STATE_FILE = "stand.json"
    private const val FILE_BYTES = 4L * 1024 * 1024
    private const val TOTAL_BYTES = 100L * 1024 * 1024
    private const val PASS_TIMEOUT_MS = 25_000L
    private const val SETTLE_MS = 4_000L
    private const val MIN_NEXT = 2

    private const val UA_ANDROID = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private const val UA_DESKTOP = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val UA_IPHONE = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_2 like Mac OS X) " +
        "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.2 Mobile/15E148 Safari/604.1"
    private const val UA_MAC = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) " +
        "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.2 Safari/605.1.15"
    private const val UA_TV = "Mozilla/5.0 (SMART-TV; Linux; Tizen 6.0) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) 85.0.4183.93/6.0 TV Safari/537.36"
    private const val UA_CONSOLE = "Mozilla/5.0 (PlayStation; PlayStation 5/8.20) " +
        "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.4 Safari/605.1.15"

    private class Variant(val label: String, val url: String, val ua: String)

    /** What is tried without any advice from the hub. The hub can add its own ideas. */
    private val builtIn = listOf(
        Variant("mweb", "https://m.youtube.com/watch?v={id}", UA_ANDROID),
        Variant("web", "https://www.youtube.com/watch?v={id}", UA_DESKTOP),
        Variant("embed", "https://www.youtube.com/embed/{id}", UA_DESKTOP),
        Variant("tv", "https://www.youtube.com/tv#/watch?v={id}", UA_TV),
        Variant("mweb_iphone", "https://m.youtube.com/watch?v={id}", UA_IPHONE),
        Variant("web_safari", "https://www.youtube.com/watch?v={id}", UA_MAC),
        Variant("embed_mobile", "https://www.youtube.com/embed/{id}", UA_ANDROID),
        Variant("music", "https://music.youtube.com/watch?v={id}", UA_DESKTOP),
        Variant("tv_console", "https://www.youtube.com/tv#/watch?v={id}", UA_CONSOLE),
        Variant("embed_tv", "https://www.youtube.com/embed/{id}", UA_TV),
        Variant("shorts_mweb", "https://m.youtube.com/shorts/{id}", UA_ANDROID)
    )

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var app: Application

    @Volatile
    private var enabled = true

    @Volatile
    private var everyWifiS = 300

    @Volatile
    private var everyMobileS = 1200

    @Volatile
    private var hubIdeas: List<Variant> = emptyList()

    @Volatile
    private var running = false

    @Volatile
    private var lastPass = 0L

    private val dir: File get() = File(Lab.labDir, DIR)

    fun init(application: Application) {
        app = application
    }

    /** Takes over what the hub says about research: on or off, how often, and its own ideas. */
    fun configure(config: JsonObject) {
        try {
            val research = config.getObject("research")
            enabled = research.getBoolean("enabled", true)
            everyWifiS = research.getInt("everyWifiS", 300).coerceIn(60, 86_400)
            everyMobileS = research.getInt("everyMobileS", 1200).coerceIn(120, 86_400)
            val ideas = ArrayList<Variant>()
            for (item in research.getArray("ideas")) {
                val idea = item as? JsonObject ?: continue
                val label = idea.getString("label") ?: continue
                val url = idea.getString("url") ?: continue
                val ua = idea.getString("ua") ?: UA_DESKTOP
                if (Regex("[a-z0-9_]{2,24}").matches(label) && allowedPage(url) &&
                    ua.length in 10..300 && ideas.size < 20
                ) {
                    ideas.add(Variant(label, url, ua))
                }
            }
            hubIdeas = ideas
        } catch (t: Throwable) {
            Log.w(TAG, "configure failed", t)
        }
    }

    /**
     * Called when a video is loaded and plays. Starts a pass if research is on, none is running
     * and the last one was long enough ago (rarer on mobile data).
     */
    @JvmStatic
    fun maybeRun(videoId: String?) {
        try {
            if (videoId == null || !enabled || running || !::app.isInitialized) {
                return
            }
            val network = ExtractionLab.getHost().network()
            val every = when (network) {
                "wifi", "other" -> everyWifiS
                "mobile" -> everyMobileS
                else -> return
            }
            if (System.currentTimeMillis() - lastPass < every * 1000L) {
                return
            }
            running = true
            lastPass = System.currentTimeMillis()
            io.execute {
                try {
                    val state = readState()
                    val variant = pick(state)
                    main.post { startPass(videoId, variant, network, state) }
                } catch (t: Throwable) {
                    Log.w(TAG, "pass could not start", t)
                    running = false
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "maybeRun failed", t)
            running = false
        }
    }

    // ---- One pass ----

    private fun all(): List<Variant> {
        val known = HashSet<String>()
        return (hubIdeas + builtIn).filter { known.add(it.label) }
    }

    /** The first of the possibilities written down last time, else the one tried least. */
    private fun pick(state: JsonObject): Variant {
        val variants = all()
        for (label in state.getArray("next")) {
            variants.firstOrNull { it.label == label }?.let { return it }
        }
        val tried = state.getObject("tried")
        return variants.minByOrNull { tried.getObject(it.label).getLong("last", 0) }!!
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun startPass(videoId: String, variant: Variant, network: String, state: JsonObject) {
        var webView: WebView? = null
        var finished = false
        val started = System.currentTimeMillis()
        val url = variant.url.replace("{id}", videoId)

        fun finish(result: JsonObject) {
            if (finished) {
                return
            }
            finished = true
            try {
                webView?.stopLoading()
                webView?.loadUrl("about:blank")
                webView?.destroy()
            } catch (t: Throwable) {
                Log.w(TAG, "closing the page failed", t)
            }
            val ms = System.currentTimeMillis() - started
            io.execute {
                try {
                    conclude(videoId, variant, url, network, ms, result, state)
                } catch (t: Throwable) {
                    Log.w(TAG, "pass could not be written down", t)
                } finally {
                    running = false
                }
            }
        }

        try {
            // Without this, YouTube shows visitors from Europe a consent page instead
            CookieManager.getInstance()
                .setCookie("https://www.youtube.com", "SOCS=CAI; Domain=.youtube.com; Path=/; Secure")
            val view = WebView(app)
            webView = view
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.userAgentString = variant.ua
            view.settings.mediaPlaybackRequiresUserGesture = true // look, do not play
            view.settings.blockNetworkImage = true
            view.settings.allowFileAccess = false // a foreign page: no way to files of the app
            view.settings.allowContentAccess = false
            view.addJavascriptInterface(
                object {
                    @JavascriptInterface
                    fun report(json: String) {
                        main.post { finish(parse(json)) }
                    }
                },
                "LabForschung"
            )
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(view, HOOK_JS, setOf("*"))
            }
            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean = request.isForMainFrame && !allowedPage(request.url.toString())

                override fun onPageFinished(view: WebView, finishedUrl: String?) {
                    main.postDelayed({
                        if (!finished) {
                            try {
                                view.evaluateJavascript(COLLECT_JS, null)
                            } catch (t: Throwable) {
                                finish(error("collect: $t"))
                            }
                        }
                    }, SETTLE_MS)
                }
            }
            main.postDelayed({ finish(error("timeout")) }, PASS_TIMEOUT_MS)
            view.loadUrl(url)
        } catch (t: Throwable) {
            finish(error("start: $t"))
        }
    }

    private fun error(text: String): JsonObject =
        JsonObject().also { it["error"] = text.take(200) }

    private fun parse(json: String): JsonObject = try {
        if (json.length > 60_000) error("too long") else JsonParser.`object`().from(json)
    } catch (e: Exception) {
        error("unreadable")
    }

    /** Writes the pass down, notes what is new, and decides what to try next. */
    private fun conclude(
        videoId: String,
        variant: Variant,
        url: String,
        network: String,
        ms: Long,
        result: JsonObject,
        state: JsonObject
    ) {
        val now = System.currentTimeMillis()
        val seen = state.getObject("seen")
        val found = ArrayList<String>()
        val calls = JsonArray()

        fun note(name: Any?, version: Any?, how: String) {
            if (name is String && version is String && name.length < 40 && version.length < 40) {
                val key = "$name/$version"
                if (!seen.has(key)) {
                    seen[key] = now
                    found.add("$key ($how)")
                }
            }
        }
        val cfg = result.getObject("cfg")
        note(cfg.getString("name"), cfg.getString("version"), "Seite ${variant.label}")
        for (item in result.getArray("calls")) {
            val call = item as? JsonObject ?: continue
            val client = call.getObject("client")
            note(client.getString("clientName"), client.getString("clientVersion"), "Abruf ${call.getString("path")}")
            if (calls.size < 8) {
                calls.add(
                    listOf(
                        call.getString("path", "?"),
                        client.getString("clientName", "?"),
                        client.getString("clientVersion", "?"),
                        if (call.getBoolean("pot", false)) "pot" else "-",
                        call.getObject("resp").getString("status", "-")
                    ).joinToString(":").take(120)
                )
            }
        }

        // What to try next: never tried first, then (after a find) the same page as another
        // device, then whatever was tried longest ago. Always at least two.
        val tried = state.getObject("tried")
        val entry = tried.getObject(variant.label)
        entry["n"] = entry.getInt("n", 0) + 1
        entry["last"] = now
        if (found.isNotEmpty()) {
            entry["finds"] = entry.getInt("finds", 0) + found.size
        }
        tried[variant.label] = entry
        val variants = all()
        val next = ArrayList<String>()
        variants.filter { !tried.has(it.label) }.forEach { next.add(it.label) }
        if (found.isNotEmpty()) {
            variants.filter { it.url == variant.url && it.label != variant.label }
                .forEach { if (it.label !in next) next.add(it.label) }
        }
        variants.filter { it.label != variant.label }
            .sortedBy { tried.getObject(it.label).getLong("last", 0) }
            .forEach { if (next.size < MIN_NEXT + 1 && it.label !in next) next.add(it.label) }
        val nextList = JsonArray()
        next.take(6).forEach { nextList.add(it) }

        val initial = result.getObject("initial")
        val line = JsonObject()
        line["ts"] = now
        line["zeit"] = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(now))
        line["video"] = videoId
        line["variante"] = variant.label
        line["adresse"] = url
        line["geraet"] = variant.ua
        line["netz"] = network
        line["ms"] = ms
        line["ergebnis"] = result
        line["entdeckt"] = JsonArray().also { a -> found.forEach { a.add(it) } }
        line["naechste"] = nextList
        append(JsonWriter.string(line))

        state["next"] = nextList
        state["tried"] = tried
        // keep the list of known clients from growing without end
        if (seen.size > 400) {
            seen.entries.sortedBy { (it.value as? Number)?.toLong() ?: 0L }
                .take(seen.size - 300).map { it.key }.forEach { seen.remove(it) }
        }
        state["seen"] = seen
        LabFiles.write(File(dir, STATE_FILE), JsonWriter.string(state))

        // The short version for the hub
        Lab.record(
            Lab.event("research")
                .also { it["video"] = videoId }
                .also { it["variant"] = variant.label }
                .also { it["net"] = network }
                .also { it["ms"] = ms }
                .also { it["problem"] = result.getString("error") }
                .also { it["client"] = cfg.getString("name") }
                .also { it["version"] = cfg.getString("version") }
                .also { it["sts"] = cfg.get("sts")?.toString()?.take(12) }
                .also { it["status"] = initial.getString("status") }
                .also { it["adaptive"] = initial.getInt("adaptive", 0) }
                .also { it["direct"] = initial.getInt("url", 0) }
                .also { it["ciphered"] = initial.getInt("cipher", 0) }
                .also { it["sabr"] = initial.getBoolean("sabr", false) }
                .also { it["hls"] = initial.getBoolean("hls", false) }
                .also { it["maxH"] = initial.getInt("maxH", 0) }
                .also { it["calls"] = calls }
                .also { it["found"] = JsonArray().also { a -> found.take(6).forEach { f -> a.add(f) } } }
                .also { it["next"] = nextList }
        )
    }

    // ---- Record on the phone: at most 100 MB, oldest files go first ----

    private fun readState(): JsonObject = try {
        JsonParser.`object`().from(LabFiles.read(File(dir, STATE_FILE)))
    } catch (e: Exception) {
        JsonObject()
    }

    private fun logs(): List<File> =
        (dir.listFiles { f -> f.isFile && f.name.startsWith("protokoll-") } ?: emptyArray())
            .sortedBy { it.name }

    private fun append(line: String) {
        dir.mkdirs()
        var target = logs().lastOrNull()
        if (target == null || target.length() > FILE_BYTES) {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
            target = File(dir, "protokoll-$stamp.jsonl")
        }
        target.appendText(line + "\n")
        val files = logs().toMutableList()
        var total = files.sumOf { it.length() }
        while (total > TOTAL_BYTES && files.size > 1) {
            val oldest = files.removeAt(0)
            total -= oldest.length()
            oldest.delete()
        }
    }

    private fun allowedPage(url: String): Boolean = try {
        val uri = android.net.Uri.parse(url)
        val host = uri.host ?: ""
        uri.scheme == "https" && url.length < 300 &&
            (host == "youtube.com" || host.endsWith(".youtube.com") ||
                host == "www.youtube-nocookie.com")
    } catch (e: Exception) {
        false
    }

    // ---- What runs inside the page ----

    /** Summarises a player answer: playable or not, how many formats, of which kind. */
    private const val SUM_JS = "function __labSum(p){try{if(!p)return null;var s=p.streamingData||{};" +
        "var a=s.adaptiveFormats||[],f=s.formats||[],all=a.concat(f);" +
        "var st=p.playabilityStatus||{};var h=0;" +
        "for(var i=0;i<a.length;i++){var x=a[i];if(x.width){h=Math.max(h,Math.min(x.height||0,x.width))}}" +
        "return{status:st.status||null,reason:String(st.reason||'').slice(0,120)," +
        "adaptive:a.length,formats:f.length," +
        "url:all.filter(function(x){return !!x.url}).length," +
        "cipher:all.filter(function(x){return !!(x.signatureCipher||x.cipher)}).length," +
        "sabr:!!s.serverAbrStreamingUrl,hls:!!s.hlsManifestUrl,maxH:h}}catch(e){return null}}"

    /** Runs before the page's own code: notes every question the page sends to YouTube. */
    private const val HOOK_JS = "(function(){if(window.__labHooked)return;window.__labHooked=true;" +
        "window.__labCalls=[];" + SUM_JS +
        "window.__labSum=__labSum;" +
        "function rec(u,b){try{if(String(u).indexOf('/youtubei/v1/')<0)return null;" +
        "var r={path:String(u).split('/youtubei/v1/')[1].split('?')[0].slice(0,40)};" +
        "if(typeof b==='string'){try{var j=JSON.parse(b);var c=(j.context||{}).client||{};" +
        "r.client={clientName:c.clientName,clientVersion:c.clientVersion,clientScreen:c.clientScreen," +
        "platform:c.platform,clientFormFactor:c.clientFormFactor,deviceMake:c.deviceMake," +
        "deviceModel:c.deviceModel,osName:c.osName,osVersion:c.osVersion};" +
        "r.pot=!!(j.serviceIntegrityDimensions&&j.serviceIntegrityDimensions.poToken);" +
        "r.sts=((j.playbackContext||{}).contentPlaybackContext||{}).signatureTimestamp||null}catch(e){}}" +
        "if(window.__labCalls.length<12)window.__labCalls.push(r);return r}catch(e){return null}}" +
        "var of=window.fetch;if(of){window.fetch=function(i,o){var p=of.apply(this,arguments);" +
        "try{var u=(typeof i==='string')?i:((i&&i.url)||'');var r=rec(u,o&&o.body);" +
        "if(r&&r.path==='player'){p.then(function(x){return x.clone().json()})" +
        ".then(function(j){r.resp=__labSum(j)}).catch(function(){})}}catch(e){}return p}}" +
        "var oo=XMLHttpRequest.prototype.open,os=XMLHttpRequest.prototype.send;" +
        "XMLHttpRequest.prototype.open=function(m,u){this.__labUrl=u;return oo.apply(this,arguments)};" +
        "XMLHttpRequest.prototype.send=function(b){try{var r=rec(this.__labUrl||'',b);" +
        "if(r&&r.path==='player'){this.addEventListener('load',function(){" +
        "try{r.resp=__labSum(JSON.parse(this.responseText))}catch(e){}})}}catch(e){}" +
        "return os.apply(this,arguments)}})();"

    /** Runs when the page has settled: reads what the page knows about itself and reports. */
    private const val COLLECT_JS = "(function(){var out;try{" + SUM_JS +
        "var g=function(k){try{return (window.ytcfg&&ytcfg.get)?ytcfg.get(k):" +
        "((window.ytcfg&&ytcfg.data_)?ytcfg.data_[k]:null)}catch(e){return null}};" +
        "var ctx=g('INNERTUBE_CONTEXT')||{};var cl=ctx.client||{};" +
        "out={href:String(location.href).slice(0,200),title:String(document.title).slice(0,80)," +
        "cfg:{name:g('INNERTUBE_CLIENT_NAME')||cl.clientName||null," +
        "version:g('INNERTUBE_CLIENT_VERSION')||cl.clientVersion||null," +
        "id:g('INNERTUBE_CONTEXT_CLIENT_NAME')||null,sts:g('STS')||null," +
        "js:String(g('PLAYER_JS_URL')||'').slice(0,160)," +
        "client:{platform:cl.platform,clientFormFactor:cl.clientFormFactor,deviceMake:cl.deviceMake," +
        "deviceModel:cl.deviceModel,osName:cl.osName,osVersion:cl.osVersion," +
        "browserName:cl.browserName,browserVersion:cl.browserVersion,clientScreen:cl.clientScreen," +
        "userAgent:String(cl.userAgent||'').slice(0,200)}}," +
        "initial:__labSum(window.ytInitialPlayerResponse||null)," +
        "calls:(window.__labCalls||[]).slice(0,12)}}catch(e){out={error:String(e).slice(0,200)}}" +
        "try{LabForschung.report(JSON.stringify(out))}catch(e){}})();"
}
