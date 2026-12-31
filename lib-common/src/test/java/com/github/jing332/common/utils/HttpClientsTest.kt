package com.github.jing332.common.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class HttpClientsTest {

    @Test
    fun sharedClientHasBoundedTimeouts() {
        assertEquals(20_000, HttpClients.shared.connectTimeoutMillis)
        assertEquals(60_000, HttpClients.shared.readTimeoutMillis)
        assertEquals(60_000, HttpClients.shared.writeTimeoutMillis)
        assertEquals(0, HttpClients.shared.callTimeoutMillis)
    }

    @Test
    fun withTimeoutDerivesClientButSharesPoolAndDispatcher() {
        val derived = HttpClients.withTimeout(5_000, 5_000)
        assertSame(HttpClients.shared.dispatcher, derived.dispatcher)
        assertSame(HttpClients.shared.connectionPool, derived.connectionPool)
        assertEquals(5_000, derived.readTimeoutMillis)
        assertEquals(60_000, HttpClients.shared.readTimeoutMillis)
    }
}
