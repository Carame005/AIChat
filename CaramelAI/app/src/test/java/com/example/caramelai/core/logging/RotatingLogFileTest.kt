package com.example.caramelai.core.logging

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RotatingLogFileTest {
    @Test
    fun rotatesIntoBackupFileWhenLimitIsReached() {
        val dir = createTempDir()
        val log = RotatingLogFile(dir, maxFileBytes = 200, maxFiles = 3)

        repeat(10) { log.append("line-$it-" + "x".repeat(40)) }

        assertTrue(File(dir, RotatingLogFile.ACTIVE_NAME).exists())
        assertTrue(File(dir, "caramel.1.log").exists())
        assertFalse(File(dir, "caramel.3.log").exists())
        assertTrue(File(dir, RotatingLogFile.ACTIVE_NAME).length() <= 200)
        assertTrue(File(dir, "caramel.1.log").length() <= 200)
    }

    @Test
    fun neverKeepsMoreThanMaxFiles() {
        val dir = createTempDir()
        val log = RotatingLogFile(dir, maxFileBytes = 120, maxFiles = 3)

        repeat(100) { log.append("line-$it-" + "y".repeat(50)) }

        val files = dir.listFiles().orEmpty().filter { it.name.endsWith(".log") }
        assertTrue(files.size <= 3)
        assertFalse(File(dir, "caramel.3.log").exists())
    }

    @Test
    fun singleFileModeTruncatesInsteadOfRotating() {
        val dir = createTempDir()
        val log = RotatingLogFile(dir, maxFileBytes = 100, maxFiles = 1)

        repeat(5) { log.append("z".repeat(80)) }

        val active = File(dir, RotatingLogFile.ACTIVE_NAME)
        assertTrue(active.exists())
        assertTrue(active.length() <= 100)
        assertFalse(File(dir, "caramel.1.log").exists())
    }

    private fun createTempDir(): File =
        Files.createTempDirectory("caramel-log-test").toFile().also { it.deleteOnExit() }
}
