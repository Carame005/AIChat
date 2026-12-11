package com.example.caramelai.data.remote

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class LlmErrorClassTest {
    @Test
    fun detects503() {
        assertEquals(
            LlmErrorClass.HTTP_503,
            LlmErrorClass.from(503, "loading", null),
        )
    }

    @Test
    fun detectsContextExceededFromBody() {
        assertEquals(
            LlmErrorClass.CONTEXT_EXCEEDED,
            LlmErrorClass.from(400, "request exceeds context size / n_ctx", null),
        )
    }

    @Test
    fun detectsNetworkFromIoException() {
        assertEquals(
            LlmErrorClass.NETWORK,
            LlmErrorClass.from(null, null, IOException("connection reset")),
        )
    }

    @Test
    fun parsesHttpCodeFromMessage() {
        assertEquals(
            LlmErrorClass.HTTP_5XX,
            LlmErrorClass.from(null, null, IOException("HTTP 502")),
        )
    }
}
