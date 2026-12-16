// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.net.InetSocketAddress
import java.net.Proxy
import okhttp3.Connection
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.*
import org.junit.Test

class TransportTimingTest {
    private var at = 0L
    private val timing = TransportTiming { at }
    private val host = "private.invalid"
    private val address = InetSocketAddress.createUnresolved(host, 443)
    private val call =
        OkHttpClient()
            .newCall(
                Request.Builder().url("https://$host").header("Authorization", "private").build()
            )
    private val connection =
        object : Connection {
            override fun route() = error("do not inspect")

            override fun handshake() = error("do not inspect")

            override fun socket() = error("do not inspect")

            override fun protocol() = error("do not inspect")
        }
    private val response =
        Response.Builder()
            .request(call.request())
            .code(200)
            .protocol(Protocol.HTTP_2)
            .message("private")
            .build()

    @Test
    fun connectionAndReadDurationsAreNestedAndContentFree() {
        timing.callStart(call)
        at = 1
        timing.dnsStart(call, host)
        at = 11
        timing.dnsEnd(call, host, emptyList())
        at = 12
        timing.connectStart(call, address, Proxy.NO_PROXY)
        at = 32
        timing.secureConnectStart(call)
        at = 67
        timing.secureConnectEnd(call, null)
        at = 69
        timing.connectEnd(call, address, Proxy.NO_PROXY, Protocol.HTTP_2)
        at = 70
        timing.connectionAcquired(call, connection)
        at = 75
        timing.requestBodyStart(call)
        at = 80
        timing.requestBodyEnd(call, 343)
        at = 430
        timing.responseHeadersEnd(call, response)
        at = 450
        timing.responseBodyStart(call)
        assertFalse(timing.snapshot().has("bodyReadMs"))
        at = 705
        timing.responseBodyEnd(call, 5000)
        at = 708
        timing.callEnd(call)
        val wire = timing.snapshot()
        assertEquals(10, wire.getInt("dnsMs"))
        assertEquals(57, wire.getInt("connectMs"))
        assertEquals(35, wire.getInt("tlsMs"))
        assertEquals(70, wire.getInt("acquireMs"))
        assertTrue(wire.getBoolean("connectAttempted"))
        assertEquals(1, wire.getInt("connectAttempts"))
        assertEquals(5, wire.getInt("writeMs"))
        assertEquals(350, wire.getInt("waitMs"))
        assertEquals(20, wire.getInt("headersToBodyMs"))
        assertEquals(255, wire.getInt("bodyReadMs"))
        assertEquals(708, wire.getInt("callMs"))
        assertTrue(
            wire.keys().asSequence().all { wire.get(it) is Number || wire.get(it) is Boolean }
        )
        assertFalse(wire.toString().contains("private"))
    }

    @Test
    fun failedCallsAndSequentialRendersDoNotInheritAnEarlierExchange() {
        timing.callStart(call)
        timing.connectStart(call, address, Proxy.NO_PROXY)
        at = 10
        timing.connectEnd(call, address, Proxy.NO_PROXY, null)
        timing.connectionAcquired(call, connection)
        timing.requestBodyStart(call)
        timing.requestBodyEnd(call, 3)
        at = 50
        timing.callFailed(call, java.io.IOException("private"))
        val failed = timing.snapshot()
        assertEquals(50, failed.getInt("callMs"))
        assertTrue(failed.getBoolean("callFailed"))
        assertFalse(failed.toString().contains("private"))
        // A confirmed draft can render a second sentence using the same token.
        timing.callStart(call)
        val pending = timing.snapshot()
        assertFalse(pending.has("connectAttempted") || pending.has("callFailed"))
        assertFalse(pending.has("writeMs") || pending.has("callMs"))
        assertFalse(timing.disconnectedBeforeUpload(java.io.EOFException()))
        at = 51
        timing.connectionAcquired(call, connection)
        timing.requestBodyStart(call)
        timing.requestBodyEnd(call, 5)
        timing.callEnd(call)
        val second = timing.snapshot()
        assertEquals(1, second.getInt("callMs"))
        assertEquals(1, second.getInt("bodyAttempts"))
        assertFalse(second.has("connectMs"))
        assertFalse(second.getBoolean("connectAttempted"))
    }

    @Test
    fun noConnectEventIsDistinctFromMissingEvidenceAndAttemptsDoNotShareReadTimes() {
        timing.callStart(call)
        assertFalse(timing.snapshot().has("connectAttempted"))
        at = 3
        timing.connectionAcquired(call, connection)
        val pooled = timing.snapshot()
        assertFalse(pooled.getBoolean("connectAttempted"))
        assertFalse(pooled.has("dnsMs") || pooled.has("tlsMs") || pooled.has("connectMs"))
        timing.requestBodyStart(call)
        timing.requestBodyEnd(call, 25)
        timing.responseHeadersEnd(call, response)
        timing.responseBodyStart(call)
        timing.responseBodyEnd(call, 12)
        at = 10
        timing.requestBodyStart(call)
        assertFalse(timing.disconnectedBeforeUpload(java.io.EOFException()))
        at = 11
        timing.requestBodyEnd(call, 25)
        at = 12
        timing.responseHeadersEnd(call, response)
        val second = timing.snapshot()
        assertEquals(2, second.getInt("bodyAttempts"))
        assertFalse(second.has("bodyReadMs") || second.has("headersToBodyMs"))
        assertEquals(1, second.getInt("waitMs"))
    }
}
