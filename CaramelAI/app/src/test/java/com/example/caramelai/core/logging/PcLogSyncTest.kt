package com.example.caramelai.core.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PcLogSyncTest {
    @Test
    fun logReceiverUrlUsesDedicatedPort() {
        assertEquals(
            "http://192.168.1.10:8082/v1/client-logs",
            PcLogSync.logReceiverUrl("http://192.168.1.10:8081"),
        )
        assertEquals(
            "http://192.168.1.10:8082/v1/client-logs",
            PcLogSync.logReceiverUrl("http://192.168.1.10:8081/"),
        )
    }

    @Test
    fun logReceiverUrlRejectsInvalid() {
        assertNull(PcLogSync.logReceiverUrl(""))
        assertNull(PcLogSync.logReceiverUrl("not-a-url"))
    }
}