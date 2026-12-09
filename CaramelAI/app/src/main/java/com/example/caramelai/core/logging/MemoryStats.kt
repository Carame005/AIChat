package com.example.caramelai.core.logging

object MemoryStats {
    private const val MB = 1024L * 1024L

    fun current(): Map<String, Any?> {
        val runtime = Runtime.getRuntime()
        val used = runtime.totalMemory() - runtime.freeMemory()
        val stats = linkedMapOf<String, Any?>(
            "heapUsedMb" to used / MB,
            "heapAllocMb" to runtime.totalMemory() / MB,
            "heapMaxMb" to runtime.maxMemory() / MB,
            "threads" to Thread.activeCount(),
        )
        runCatching { android.os.Debug.getNativeHeapAllocatedSize() }
            .getOrNull()
            ?.let { stats["nativeMb"] = it / MB }
        return stats
    }
}
