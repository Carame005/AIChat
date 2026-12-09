package com.example.caramelai.core.logging

import android.content.Context
import android.os.Build
import android.os.Process

object AppInfo {
    private const val MB = 1024L * 1024L

    fun snapshot(context: Context): Map<String, Any?> {
        val versionName = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull()
        return linkedMapOf(
            "version" to versionName,
            "device" to "${Build.MANUFACTURER} ${Build.MODEL}",
            "android" to "${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
            "heapMaxMb" to Runtime.getRuntime().maxMemory() / MB,
            "pid" to Process.myPid(),
        )
    }
}
