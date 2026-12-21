// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.Protocol
import okhttp3.Response
import org.json.JSONObject

/** Never keep a Call or Connection. All payloads, addresses and headers stay out of diagnostics. */
internal class TransportTiming(private val now: () -> Long = { SystemClock.elapsedRealtime() }) :
    EventListener() {
    // First instrumented call in this process, independent of socket reuse.
    // A connection warm-up may already have run without this listener.
    private companion object {
        val firstCall = java.util.concurrent.atomic.AtomicBoolean(true)
    }

    private var firstInProcess = false
    private var started: Long? = null
    private var ended: Long? = null
    private var resolving: Long? = null
    private var resolved: Long? = null
    private var connecting: Long? = null
    private var connected: Long? = null
    private var negotiating: Long? = null
    private var secured: Long? = null
    private var acquired: Long? = null
    private var writing: Long? = null
    private var uploaded: Long? = null
    private var headers: Long? = null
    private var reading: Long? = null
    private var readEnd: Long? = null
    private var calls = 0
    private var failed = false
    private var connectAttempts = 0
    private var attempts = 0
    private var sentAudioMs: Int? = null
    private var reportedAudioMs: Int? = null

    @Synchronized
    fun audio(sent: Int, reported: Int?) {
        sentAudioMs = sent
        reportedAudioMs = reported
    }

    @Synchronized
    override fun callStart(call: Call) {
        // A single confirmation token may render two independent sentences.
        // OkHttp route retries within one call still share the attempt counters.
        if (++calls > 1) {
            resolving = null
            resolved = null
            connecting = null
            connected = null
            negotiating = null
            secured = null
            acquired = null
            writing = null
            uploaded = null
            headers = null
            reading = null
            readEnd = null
            sentAudioMs = null
            reportedAudioMs = null
            attempts = 0
            connectAttempts = 0
            failed = false
        }
        firstInProcess = firstCall.getAndSet(false)
        started = now()
        ended = null
    }

    @Synchronized
    override fun dnsStart(call: Call, domainName: String) {
        resolving = now()
        resolved = null
    }

    @Synchronized
    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
        resolved = now()
    }

    @Synchronized
    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        connectAttempts++
        connecting = now()
        connected = null
        negotiating = null
        secured = null
    }

    @Synchronized
    override fun secureConnectStart(call: Call) {
        negotiating = now()
    }

    @Synchronized
    override fun secureConnectEnd(call: Call, handshake: Handshake?) {
        secured = now()
    }

    @Synchronized
    override fun connectEnd(
        call: Call,
        inetSocketAddress: InetSocketAddress,
        proxy: Proxy,
        protocol: Protocol?,
    ) {
        connected = now()
    }

    @Synchronized
    override fun connectionAcquired(call: Call, connection: Connection) {
        acquired = now()
    }

    @Synchronized
    override fun requestBodyStart(call: Call) {
        writing = now()
        uploaded = null
        headers = null
        reading = null
        readEnd = null
        attempts++
    }

    @Synchronized
    override fun requestBodyEnd(call: Call, byteCount: Long) {
        uploaded = now()
    }

    @Synchronized
    override fun responseHeadersEnd(call: Call, response: Response) {
        headers = now()
    }

    @Synchronized
    override fun responseBodyStart(call: Call) {
        reading = now()
    }

    @Synchronized
    override fun responseBodyEnd(call: Call, byteCount: Long) {
        readEnd = now()
    }

    @Synchronized
    override fun callEnd(call: Call) {
        ended = now()
    }

    @Synchronized
    override fun callFailed(call: Call, ioe: java.io.IOException) {
        failed = true
        ended = now()
    }

    // Retry only when the HTTP client observed the call and never started
    // writing audio. Missing telemetry is not proof that no bytes were sent.
    @Synchronized
    fun disconnectedBeforeUpload(error: Exception): Boolean {
        val begin = started ?: return false
        return calls == 1 &&
            attempts == 0 &&
            headers == null &&
            now() - begin in 0L..1200L &&
            (error is java.io.EOFException ||
                error is java.net.SocketTimeoutException ||
                (error is java.net.SocketException &&
                    error !is java.net.ConnectException &&
                    error !is java.net.NoRouteToHostException))
    }

    @Synchronized
    fun snapshot(): JSONObject {
        val payload = JSONObject()
        fun duration(key: String, start: Long?, end: Long?) {
            if (start != null && end != null && end >= start) payload.put(key, end - start)
        }
        if (started != null) payload.put("firstTrackedCall", firstInProcess)
        sentAudioMs?.let { payload.put("sentAudioMs", it) }
        reportedAudioMs?.let { payload.put("reportedAudioMs", it) }
        // No acquisition is unknown. An acquisition without connectStart is a pool
        // signal, not proof that a specific preflight connection was used.
        if (acquired != null) payload.put("connectAttempted", connectAttempts > 0)
        if (connectAttempts > 0) payload.put("connectAttempts", connectAttempts)
        if (attempts > 0) payload.put("bodyAttempts", attempts)
        if (failed) payload.put("callFailed", true)
        // DNS and the last connect are inside acquisition. TLS is inside connect.
        duration("dnsMs", resolving, resolved)
        duration("connectMs", connecting, connected)
        duration("tlsMs", negotiating, secured)
        duration("acquireMs", started, acquired)
        duration("writeMs", writing, uploaded)
        duration("waitMs", uploaded, headers)
        // The consumer may pace reads with playback. This is not server inference time.
        duration("headersToBodyMs", headers, reading)
        duration("bodyReadMs", reading, readEnd)
        duration("callMs", started, ended)
        return payload
    }
}
