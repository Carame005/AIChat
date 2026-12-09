package com.example.caramelai.core.logging

import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * Logs one line per HTTP call: method, path, status, time to first byte and body
 * sizes. Request headers are never read, so the bearer token never reaches the log.
 */
class RedactingHttpInterceptor(private val logger: AppLogger) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val startNanos = System.nanoTime()
        return try {
            val response = chain.proceed(request)
            logger.d(
                LogCategory.HTTP,
                "http",
                fields = linkedMapOf(
                    "method" to request.method,
                    "path" to request.url.encodedPath,
                    "status" to response.code,
                    "ttfbMs" to LogFormat.elapsedMs(startNanos),
                    "reqBytes" to request.body?.contentLength(),
                    "respBytes" to response.body?.contentLength(),
                ),
            )
            response
        } catch (error: IOException) {
            logger.e(
                LogCategory.HTTP,
                "http.fail",
                error,
                fields = linkedMapOf(
                    "method" to request.method,
                    "path" to request.url.encodedPath,
                    "ms" to LogFormat.elapsedMs(startNanos),
                ),
            )
            throw error
        }
    }
}
