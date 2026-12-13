package com.example.caramelai

import android.app.Application
import android.content.ComponentCallbacks2
import android.os.SystemClock
import com.example.caramelai.core.logging.AppInfo
import com.example.caramelai.core.logging.AppLogger
import com.example.caramelai.core.logging.LogCategory
import com.example.caramelai.core.logging.LogConfig
import com.example.caramelai.core.logging.PcLogSync
import com.example.caramelai.data.settings.AppLanguage
import com.example.caramelai.di.AppContainer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
class CaramelApp : Application() {
    lateinit var container: AppContainer
        private set

    private lateinit var logger: AppLogger
    private lateinit var pcLogSync: PcLogSync

    override fun onCreate() {
        super.onCreate()
        logger = AppLogger.create(this, LogConfig())
        installCrashHandler()
        container = AppContainer(this, logger)
        pcLogSync = PcLogSync(this, container.settingsRepository, logger)
        pcLogSync.start()
        logger.sessionStart(AppInfo.snapshot(this))

        // Apply saved language once. Do NOT also apply a placeholder in MainActivity —
        // that caused an en/es recreate loop (DataStore vs AppSettings defaults).
        val startedAt = SystemClock.elapsedRealtime()
        val language = runBlocking {
            container.settingsRepository.settings.first().language
        }
        val elapsedMs = SystemClock.elapsedRealtime() - startedAt
        if (elapsedMs > SLOW_STARTUP_MS) {
            logger.w(
                LogCategory.APP,
                "startup.slowSettings",
                fields = mapOf("ms" to elapsedMs),
            )
        }
        AppLanguage.apply(language)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!::logger.isInitialized) return
        logger.memory(
            LogCategory.MEMORY,
            "onTrimMemory",
            fields = linkedMapOf("level" to level, "name" to trimName(level)),
        )
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND && ::pcLogSync.isInitialized) {
            runBlocking { kotlin.runCatching { pcLogSync.uploadPending() } }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (!::logger.isInitialized) return
        logger.w(LogCategory.MEMORY, "onLowMemory")
        logger.memory(LogCategory.MEMORY, "onLowMemory.memory")
    }

    private fun installCrashHandler() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                logger.e(
                    LogCategory.APP,
                    "uncaughtException",
                    error,
                    fields = linkedMapOf("thread" to thread.name),
                )
            }
            logger.flushBlocking()
            if (::pcLogSync.isInitialized) {
                runBlocking { kotlin.runCatching { pcLogSync.uploadPending() } }
            }
            if (previousHandler != null) {
                previousHandler.uncaughtException(thread, error)
            } else {
                Runtime.getRuntime().halt(1)
            }
        }
    }

    companion object {
        private const val SLOW_STARTUP_MS = 100L

        @Suppress("DEPRECATION")
        private fun trimName(level: Int): String = when (level) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> "RUNNING_MODERATE"
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> "RUNNING_LOW"
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> "RUNNING_CRITICAL"
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> "UI_HIDDEN"
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> "BACKGROUND"
            ComponentCallbacks2.TRIM_MEMORY_MODERATE -> "MODERATE"
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "COMPLETE"
            else -> "UNKNOWN"
        }
    }
}
