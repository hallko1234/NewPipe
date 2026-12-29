package org.schabi.newpipe.lab

import android.content.Context
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import java.io.File
import java.security.MessageDigest

/**
 * The live part of the user interface: web screens which are edited on the hub and mirrored
 * to the phone, so that they also open without a connection.
 *
 * "live" is the working state, which changes whenever the hub changes. Saved states are
 * snapshots of the whole interface, kept on the hub; the newest one is also kept here as the
 * fallback in case the working state does not load.
 */
object LabUi {
    private const val MANIFEST = "manifest.json"

    @Volatile
    private var rejectedVersion = ""

    /**
     * Puts the screens built into the app in place: in a build without a server whenever the
     * app brought newer ones, otherwise only if there are none yet.
     */
    fun installBundled(context: Context) {
        try {
            val names = context.assets.list("lab/ui") ?: return
            if (names.isEmpty()) {
                return
            }
            val version = "eingebaut-" + Lab.LAB_BUILD
            val current = localVersion(context)
            if (current == version || (Lab.hasHub && current.isNotEmpty())) {
                return
            }
            val dir = liveDir(context)
            dir.mkdirs()
            for (name in names) {
                if (isSafePath(name)) {
                    context.assets.open("lab/ui/$name").use { input ->
                        File(dir, name).outputStream().use { input.copyTo(it) }
                    }
                }
            }
            File(dir, MANIFEST).writeText("{\"version\":\"$version\",\"files\":[]}")
        } catch (e: Exception) {
            Lab.uiError("ui-builtin", e.toString())
        }
    }

    fun liveDir(context: Context): File =
        File(Lab.labDir, "ui/live")

    fun savedDir(context: Context): File =
        File(Lab.labDir, "ui/saved")

    fun localVersion(context: Context): String = try {
        JsonParser.`object`().from(File(liveDir(context), MANIFEST).readText())
            .getString("version", "")
    } catch (e: Exception) {
        ""
    }

    /**
     * Brings the local mirror of the working state in line with the hub. Network; call from a
     * background thread.
     *
     * @return the new version if something changed, null if not (or if the hub is not reachable)
     */
    fun sync(context: Context): String? {
        val text = Lab.hubGet("/ui/manifest") ?: return null
        val manifest = try {
            JsonParser.`object`().from(text)
        } catch (e: Exception) {
            return null
        }
        val version = manifest.getString("version") ?: return null
        if (version == localVersion(context)) {
            return null
        }
        // Screens run inside the app, so they are only taken over with the hub's signature
        val listed = manifest.getArray("files").filterIsInstance<JsonObject>()
            .sortedBy { it.getString("path", "") }
            .joinToString("") { it.getString("path", "") + ":" + it.getString("sha256", "") + "\n" }
        if (!LabModules.signatureValid(listed.toByteArray(), manifest.getString("sig"))) {
            if (version != rejectedVersion) {
                rejectedVersion = version
                Lab.uiError("ui-sync", "Bildschirme $version ohne gültige Unterschrift, nicht übernommen")
            }
            return null
        }
        val dir = liveDir(context)
        dir.mkdirs()
        val wanted = HashSet<String>()
        for (entry in manifest.getArray("files")) {
            val file = entry as? JsonObject ?: continue
            val path = file.getString("path") ?: continue
            if (!isSafePath(path)) {
                continue
            }
            wanted.add(path)
            val target = File(dir, path)
            if (target.isFile && sha256(target.readBytes()) == file.getString("sha256")) {
                continue
            }
            val bytes = Lab.hubGetBytes("/ui/file?path=" + java.net.URLEncoder.encode(path, "UTF-8"))
                ?: return null
            if (sha256(bytes) != file.getString("sha256")) {
                return null
            }
            target.parentFile?.mkdirs()
            val tmp = File(target.path + ".tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                target.delete()
                tmp.renameTo(target)
            }
        }
        // Files which no longer exist on the hub disappear here as well
        dir.walkTopDown().filter { it.isFile && it.name != MANIFEST }.forEach {
            if (it.relativeTo(dir).path.replace(File.separatorChar, '/') !in wanted) {
                it.delete()
            }
        }
        File(dir, MANIFEST).writeText(text)
        return version
    }

    /** Keeps a copy of the working state as the local fallback. */
    fun keepAsFallback(context: Context) {
        val live = liveDir(context)
        if (!File(live, MANIFEST).isFile) {
            return
        }
        val saved = savedDir(context)
        saved.deleteRecursively()
        live.copyRecursively(saved, overwrite = true)
    }

    private fun isSafePath(path: String): Boolean =
        !path.startsWith("/") && !path.contains("..") && !path.contains('\\') &&
            path.length < 200

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
