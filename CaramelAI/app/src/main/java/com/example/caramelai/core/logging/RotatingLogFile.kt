package com.example.caramelai.core.logging

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter

/**
 * Appends to a fixed-size, rotating log file. Each append opens/writes/flushes/closes
 * on purpose: if the process dies (OOM, crash) the last entry is already on disk.
 * Must be called from a single background writer.
 */
internal class RotatingLogFile(
    private val dir: File,
    private val maxFileBytes: Long,
    private val maxFiles: Int,
) {
    private val activeFile = File(dir, ACTIVE_NAME)

    fun append(line: String) {
        dir.mkdirs()
        rotateIfNeeded(line.toByteArray(Charsets.UTF_8).size + 1)
        FileOutputStream(activeFile, true).use { stream ->
            OutputStreamWriter(stream, Charsets.UTF_8).use { writer ->
                writer.write(line)
                writer.write("\n")
                writer.flush()
            }
        }
    }

    private fun rotateIfNeeded(incomingBytes: Int) {
        if (activeFile.length() + incomingBytes <= maxFileBytes) return
        if (maxFiles <= 1) {
            activeFile.delete()
            return
        }
        File(dir, name(maxFiles - 1)).delete()
        for (index in maxFiles - 2 downTo 1) {
            val from = File(dir, name(index))
            if (from.exists()) from.renameTo(File(dir, name(index + 1)))
        }
        if (activeFile.exists()) activeFile.renameTo(File(dir, name(1)))
    }

    private fun name(index: Int): String = if (index == 0) ACTIVE_NAME else "caramel.$index.log"

    companion object {
        const val ACTIVE_NAME = "caramel.log"
    }
}
