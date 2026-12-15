// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.SystemClock
import java.net.InetSocketAddress
import java.net.Proxy
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Response
import org.json.JSONObject

/** Never keep a Call or Connection. All payloads, addresses and headers stay out of diagnostics. */
internal class TransportTiming(private val now: () -> Long = { SystemClock.elapsedRealtime() }) :
    EventListener() {
    private var started: Long? = null
    private var acquired: Long? = null
    private var writing: Long? = null
    private var uploaded: Long? = null
    private var headers: Long? = null
    private var connected = false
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
        started = now()
    }

    @Synchronized
    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        connected = true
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
    fun snapshot(): JSONObject {
        val payload = JSONObject()
        fun duration(key: String, start: Long?, end: Long?) {
            if (start != null && end != null && end >= start) payload.put(key, end - start)
        }
        sentAudioMs?.let { payload.put("sentAudioMs", it) }
        reportedAudioMs?.let { payload.put("reportedAudioMs", it) }
        if (acquired != null) payload.put("connectAttempted", connected)
        if (attempts > 0) payload.put("bodyAttempts", attempts)
        duration("acquireMs", started, acquired)
        duration("writeMs", writing, uploaded)
        duration("waitMs", uploaded, headers)
        return payload
    }
}
