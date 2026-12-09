package com.example.caramelai.core.logging

data class LogConfig(
    val minLevel: LogLevel = LogLevel.D,
    val logcat: Boolean = true,
    val file: Boolean = true,
    val maxFileBytes: Long = 2L * 1024 * 1024,
    val maxFiles: Int = 3,
    val previewChars: Int = 180,
)
