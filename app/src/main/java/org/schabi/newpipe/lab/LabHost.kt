package org.schabi.newpipe.lab

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import com.grack.nanojson.JsonWriter
import java.io.File
import org.schabi.newpipe.extractor.services.youtube.ExtractionLab
import org.schabi.newpipe.util.potoken.PoTokenProviderImpl

/**
 * What the app offers to extractor modules: a small permanent store for what a module learns
 * on this phone, the kind of network the phone is on, and further services by name (the proof
 * of origin which YouTube's own page code computes in an invisible browser, facts about the app).
 */
class LabHost(private val app: Application, private val file: File) : ExtractionLab.Host {
    private val values: JsonObject = try {
        JsonParser.`object`().from(LabFiles.read(file))
    } catch (e: Exception) {
        JsonObject()
    }

    @Synchronized
    override fun get(key: String): String? = values.getString(key)

    @Synchronized
    override fun put(key: String, value: String?) {
        if (value == null) {
            values.remove(key)
        } else if (key.length <= 100 && value.length <= 20_000 && values.size < 200) {
            values[key] = value
        } else {
            return
        }
        LabFiles.write(file, JsonWriter.string(values))
    }

    override fun network(): String = try {
        val manager = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork)
        when {
            capabilities == null -> "none"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            else -> "other"
        }
    } catch (t: Throwable) {
        "other"
    }

    override fun service(name: String, argument: String?): String? = try {
        when (name) {
            // May take a few seconds the first time; modules call it off the main thread
            "poToken" -> PoTokenProviderImpl.getWebClientPoToken(argument ?: "")?.let { token ->
                val answer = JsonObject()
                answer["visitorData"] = token.visitorData
                answer["playerPot"] = token.playerRequestPoToken
                answer["streamingPot"] = token.streamingDataPoToken
                JsonWriter.string(answer)
            }
            "info" -> {
                val answer = JsonObject()
                answer["build"] = Lab.LAB_BUILD
                answer["sdk"] = Build.VERSION.SDK_INT
                answer["model"] = Build.MODEL
                JsonWriter.string(answer)
            }
            else -> null
        }
    } catch (t: Throwable) {
        null
    }
}
