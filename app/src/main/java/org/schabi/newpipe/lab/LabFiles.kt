package org.schabi.newpipe.lab

import java.io.File

/** Small text files in the app's private storage; never throws. */
object LabFiles {
    fun read(file: File): String = try {
        file.readText().trim()
    } catch (e: Exception) {
        ""
    }

    fun write(file: File, text: String) {
        try {
            file.parentFile?.mkdirs()
            file.writeText(text)
        } catch (ignored: Exception) {
        }
    }
}
