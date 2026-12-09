package com.example.caramelai.core.logging

enum class LogCategory(val tag: String) {
    APP("APP"),
    LIFECYCLE("LIFE"),
    MEMORY("MEM"),
    NET("NET"),
    HTTP("HTTP"),
    CHAT("CHAT"),
    PROMPT("PROMPT"),
    SUMMARY("SUM"),
    UI("UI"),
    SETTINGS("SET"),
}
