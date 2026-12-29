package org.schabi.newpipe.lab

import android.app.Application
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import com.grack.nanojson.JsonArray
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import com.grack.nanojson.JsonWriter
import dalvik.system.DexClassLoader
import dalvik.system.InMemoryDexClassLoader
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import org.schabi.newpipe.BuildConfig
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.services.youtube.ExtractionLab

/**
 * Loads extractor modules from the hub while the app is running.
 *
 * A module is only ever used if it is signed with the hub's key, and it is only switched to
 * after it passed a trial run on this very phone: nothing that worked with the module in use
 * may fail with the new one. Old and new module exist side by side during the trial; this
 * uses Android's regular class loading and needs no restart.
 */
object LabModules {
    private const val TAG = "NewPipeLabModules"

    /** Public half of the hub's signing key (EC P-256). The private half never leaves the hub. */
    // The key modules and screens of a private build are checked against; empty in the open
    // build, which therefore accepts nothing from outside
    private val PUBLIC_KEY: String = BuildConfig.LAB_MODULE_KEY
    private const val ACTIVE = "active.json"
    private const val STARTS = "starts"
    private const val BAD = "bad_versions"
    private const val MAX_UNHEALTHY_STARTS = 2
    private const val HEALTHY_AFTER_MS = 20_000L
    private const val MAX_TESTS_OK = 3
    private const val MAX_TESTS_FAILED = 2

    /** "eingebaut", "geladen", "zurückgefallen" or "Fehler: …", for the status dialog. */
    @Volatile
    var state: String = "eingebaut"
        private set

    private val dir: File get() = File(Lab.labDir, "module")

    /**
     * Puts the module which was active last time back in place. If the app did not get
     * healthy with it twice in a row, it is set aside and the built-in module is used.
     */
    fun loadActiveAtStart(app: Application) {
        try {
            val active = try {
                JsonParser.`object`().from(LabFiles.read(File(dir, ACTIVE)))
            } catch (e: Exception) {
                return
            }
            val version = active.getString("version") ?: return
            val starts = LabFiles.read(File(dir, STARTS)).toIntOrNull() ?: 0
            if (starts >= MAX_UNHEALTHY_STARTS) {
                deactivate(markBad = true)
                state = "zurückgefallen"
                Lab.record(Lab.event("module_rolled_back").also { it["version"] = version })
                return
            }
            LabFiles.write(File(dir, STARTS), (starts + 1).toString())

            val bytes = File(dir, "$version.dex").readBytes()
            if (!signatureValid(bytes, active.getString("sig"))) {
                deactivate(markBad = false)
                state = "Fehler: Signatur"
                return
            }
            ExtractionLab.setModule(instantiate(app, bytes, version, active.getString("class")))
            state = "geladen"
            Handler(Looper.getMainLooper()).postDelayed(
                { File(dir, STARTS).delete() },
                HEALTHY_AFTER_MS
            )
        } catch (t: Throwable) {
            Log.w(TAG, "loading the active module failed", t)
            ExtractionLab.setModule(null)
            state = "Fehler: " + t.javaClass.simpleName
        }
    }

    /**
     * Looks at the module the hub offers: downloads it, checks its signature, tries it and, if
     * it is no worse than the module in use, switches to it. Network; background thread only.
     *
     * @return "none", "invalid", "rejected", "postponed" or "activated"
     */
    @Synchronized
    fun consider(app: Application, offer: JsonObject, tests: JsonObject): String {
        val version = offer.getString("version") ?: return "none"
        val className = offer.getString("class") ?: return "none"
        val sha256 = offer.getString("sha256") ?: return "none"
        val sig = offer.getString("sig") ?: return "none"
        if (version == ExtractionLab.getVersion() ||
            LabFiles.read(File(dir, BAD)).lines().contains(version)
        ) {
            return "none"
        }

        val bytes = Lab.hubGetBytes("/module.dex") ?: return "none"
        if (!Lab.sha256(bytes).equals(sha256, ignoreCase = true) || !signatureValid(bytes, sig)) {
            Lab.record(Lab.event("module_invalid").also { it["version"] = version })
            return "invalid"
        }

        val candidate = try {
            instantiate(app, bytes, version, className)
        } catch (t: Throwable) {
            markBad(version)
            Lab.record(
                Lab.event("module_rejected")
                    .also { it["version"] = version }
                    .also { it["reason"] = "lädt nicht: $t".take(300) }
            )
            return "rejected"
        }

        val trial = trial(candidate, tests)
        val passed = trial.getBoolean("passed")
        val undecided = trial.getBoolean("undecided")
        Lab.record(
            Lab.event(
                when {
                    passed -> "module_activated"
                    undecided -> "module_postponed"
                    else -> "module_rejected"
                }
            )
                .also { it["version"] = version }
                .also { it["previous"] = ExtractionLab.getVersion() }
                .also { it["trial"] = trial }
        )
        if (undecided) {
            // Nothing loaded with either module (no network, or YouTube refuses this address):
            // that says nothing about the candidate, so it is tried again later
            return "postponed"
        }
        if (!passed) {
            markBad(version)
            return "rejected"
        }

        // Keep it for the next start, then switch: effective with the next video
        dir.mkdirs()
        val file = File(dir, "$version.dex")
        file.delete()
        file.writeBytes(bytes)
        file.setReadOnly()
        val active = JsonObject()
        active["version"] = version
        active["class"] = className
        active["sig"] = sig
        LabFiles.write(File(dir, ACTIVE), JsonWriter.string(active))
        File(dir, STARTS).delete()
        dir.listFiles()?.filter { it.name.endsWith(".dex") && it != file }?.forEach { it.delete() }
        ExtractionLab.setModule(candidate)
        state = "geladen"
        return "activated"
    }

    fun deactivate(markBad: Boolean) {
        try {
            if (markBad) {
                val version = try {
                    JsonParser.`object`().from(LabFiles.read(File(dir, ACTIVE))).getString("version")
                } catch (e: Exception) {
                    null
                }
                version?.let { markBad(it) }
            }
            ExtractionLab.setModule(null)
            File(dir, ACTIVE).delete()
            File(dir, STARTS).delete()
            state = "eingebaut"
        } catch (t: Throwable) {
            Log.w(TAG, "deactivate failed", t)
        }
    }

    private fun markBad(version: String) {
        val file = File(dir, BAD)
        val known = LabFiles.read(file).lines().filter { it.isNotBlank() }.takeLast(30)
        LabFiles.write(file, (known + version).distinct().joinToString("\n"))
    }

    internal fun signatureValid(bytes: ByteArray, sig: String?): Boolean = try {
        require(PUBLIC_KEY.isNotEmpty())
        val key = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(Base64.decode(PUBLIC_KEY, Base64.DEFAULT)))
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(key)
        verifier.update(bytes)
        sig != null && verifier.verify(Base64.decode(sig, Base64.DEFAULT))
    } catch (t: Throwable) {
        Log.w(TAG, "signature check failed", t)
        false
    }

    private fun instantiate(
        app: Application,
        bytes: ByteArray,
        version: String,
        className: String?
    ): ExtractionLab.PlayerModule {
        val parent = LabModules::class.java.classLoader
        val loader: ClassLoader = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            InMemoryDexClassLoader(ByteBuffer.wrap(bytes), parent)
        } else {
            val file = File(app.codeCacheDir, "labmodule-$version.dex")
            file.delete()
            file.writeBytes(bytes)
            file.setReadOnly()
            DexClassLoader(file.path, app.codeCacheDir.path, null, parent)
        }
        val module = loader.loadClass(className).getDeclaredConstructor().newInstance()
            as ExtractionLab.PlayerModule
        check(module.version() == version) { "module says ${module.version()}, hub said $version" }
        return module
    }

    /**
     * Tries the candidate on the videos the hub picked from the record: some which loaded
     * lately and some which did not. A video the candidate cannot load is tried with the
     * module in use as well; only if that one loads it, the candidate is worse.
     */
    private fun trial(candidate: ExtractionLab.PlayerModule, tests: JsonObject): JsonObject {
        val result = JsonObject()
        val details = JsonArray()
        var regressions = 0
        var fixed = 0
        var loaded = 0
        val current = ExtractionLab.getModule()
        val okIds = ids(tests.getArray("ok"), MAX_TESTS_OK)
        val failedIds = ids(tests.getArray("failed"), MAX_TESTS_FAILED)

        ExtractionLab.setRecordTag("trial")
        try {
            for (id in okIds + failedIds) {
                val entry = JsonObject()
                entry["video"] = id
                entry["list"] = if (id in okIds) "ok" else "failed"
                val candidateError = run(candidate, id)
                entry["candidate"] = candidateError ?: "ok"
                if (candidateError == null) {
                    loaded++
                    if (id in failedIds) {
                        fixed++
                    }
                } else {
                    val currentError = run(current, id)
                    entry["current"] = currentError ?: "ok"
                    if (currentError == null) {
                        regressions++
                    }
                }
                details.add(entry)
            }
        } finally {
            ExtractionLab.setRecordTag(null)
        }
        result["tested"] = okIds.size + failedIds.size
        result["regressions"] = regressions
        result["fixed"] = fixed
        result["details"] = details
        result["loaded"] = loaded
        val tested = okIds.size + failedIds.size
        // Without any test video there is nothing to compare with; otherwise the candidate
        // has to show at least once that it can load a video
        result["undecided"] = regressions == 0 && tested > 0 && loaded == 0
        result["passed"] = regressions == 0 && (tested == 0 || loaded > 0)
        return result
    }

    private fun ids(array: JsonArray, max: Int): List<String> =
        array.filterIsInstance<String>().filter { it.length == 11 }.distinct().take(max)

    /** @return null if the video loaded, otherwise a short description of the error */
    private fun run(module: ExtractionLab.PlayerModule, videoId: String): String? = try {
        module.fetchPlayer(
            videoId,
            NewPipe.getPreferredLocalization(),
            NewPipe.getPreferredContentCountry()
        )
        null
    } catch (t: Throwable) {
        (t.javaClass.simpleName + ": " + t.message).take(200)
    }
}
