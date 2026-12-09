package com.example.caramelai.core.logging

enum class LogLevel(val letter: Char, val rank: Int) {
    V('V', 0),
    D('D', 1),
    I('I', 2),
    W('W', 3),
    E('E', 4);

    fun enabledBy(minLevel: LogLevel): Boolean = rank >= minLevel.rank
}
