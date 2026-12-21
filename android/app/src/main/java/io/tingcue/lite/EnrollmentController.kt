// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONObject

/** Accessed under the controller lock. The fourth sample is only a verification challenge. */
internal class EnrollmentSamples {
    private val parts = mutableListOf<FloatArray>()
    val size
        get() = parts.size

    var verified = false
        private set

    fun accept(vector: FloatArray) {
        check(!verified) { "STALE" }
        check(vector.validVoice()) { "NO_SIGNAL" }
        // An exact replay cannot stand in for a new recording.
        check(parts.none { it.contentEquals(vector) }) { if (size == 3) "VERIFY" else "NO_SIGNAL" }
        if (size < 3) {
            if (parts.any { cosine(vector, it) !in 0.45..1.0 }) {
                clear()
                error("MISMATCH")
            }
            parts.add(vector.copyOf())
            return
        }
        val candidate = averageVoice(parts)
        try {
            check(OwnerPolicy().classify(cosine(vector, candidate)) == Identity.SELF) { "VERIFY" }
            verified = true
        } finally {
            candidate.fill(0f)
        }
    }

    fun template(): FloatArray {
        check(verified) { "STALE" }
        return averageVoice(parts)
    }

    fun clear() {
        parts.forEach { it.fill(0f) }
        parts.clear()
        verified = false
    }
}

/** One owner and one capture worker per application. Discard all partial segments on exit. */
internal class EnrollmentController(private val app: TingCue) {
    private val audio = EnrollmentAudio(app.assets)
    private val vault by lazy { OwnerVault(app.library) }
    private val worker = Executors.newSingleThreadExecutor()
    val matcher = OwnerMatcher()
    private val segments = EnrollmentSamples()
    @Volatile private var op: String? = null
    @Volatile private var running = false
    private var state = "idle"
    private var error = ""
    private var start = 0L
    private var invalid = false
    private val shadow = IntArray(Identity.entries.size)
    val busy
        get() = op != null || running

    init {
        worker.execute {
            runCatching { vault.clean() }
            reload()
        }
    }

    private fun reload() {
        val ticket = matcher.clear()
        try {
            if (
                app.contextFence.blocked ||
                    !vault.status().getBoolean("enabled") ||
                    app.library.allowed("paused")
            )
                return
            val voice = vault.read(audio.hash) ?: return
            try {
                matcher.install(ticket, voice)
            } finally {
                voice.fill(0f)
            }
        } catch (_: Exception) {
            vault.enable(false)
            synchronized(this) { invalid = true }
        }
    }

    fun reset() {
        matcher.clear()
        worker.execute { reload() }
    }

    @Synchronized
    fun clearMetrics() {
        shadow.fill(0)
    }

    @Synchronized
    fun observe(ticket: Long?, label: Identity) {
        if (ticket != null && matcher.ticket() == ticket) shadow[label.ordinal]++
    }

    fun status(): JSONObject {
        val info = vault.status()
        return synchronized(this) {
            info
                .put("opId", op.orEmpty())
                .put("status", state)
                .put("segment", segments.size)
                .put("reason", error)
                .put("invalid", invalid)
                .put("live", OwnerPolicy.live)
                .put("paused", app.library.allowed("paused"))
                .put(
                    "elapsed",
                    if (state == "capturing") SystemClock.elapsedRealtime() - start else 0L,
                )
                .put("counts", jsonList(shadow.toList()))
        }
    }

    @Synchronized
    fun start(id: String, segment: Int) {
        UUID.fromString(id)
        check(app.meeting.phase == "idle" && !app.meeting.previewing) { "BUSY" }
        if (op == id && (running || segment < segments.size)) return
        check(!running && (op == null || op == id)) { "BUSY" }
        check(segment == segments.size && segment in 0..3 && !segments.verified) { "STALE" }
        op = id
        running = true
        state = "capturing"
        error = ""
        start = SystemClock.elapsedRealtime()
        worker.execute {
            val pcm = ShortArray(7 * 16000)
            try {
                record(id, pcm)
                synchronized(this) {
                    if (op != id) return@execute
                    state = "checking"
                }
                val vector = audio.extract(pcm)
                try {
                    synchronized(this) {
                        if (op != id) return@execute
                        segments.accept(vector)
                        state = if (segments.verified) "ready" else "next"
                    }
                } finally {
                    vector.fill(0f)
                }
            } catch (e: Exception) {
                synchronized(this) {
                    if (op == id) {
                        state = "retry"
                        error =
                            e.message?.takeIf {
                                it in
                                    setOf(
                                        "NO_SIGNAL",
                                        "MISMATCH",
                                        "VERIFY",
                                        "OVERLAP",
                                        "CLIPPED",
                                        "UNSUPPORTED",
                                        "BUSY",
                                    )
                            } ?: "MIC_DENIED"
                    }
                }
            } finally {
                pcm.fill(0)
                running = false
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun record(id: String, dst: ShortArray) {
        val manager = app.getSystemService(AudioManager::class.java)
        check(manager.mode == AudioManager.MODE_NORMAL) { "BUSY" }
        val size =
            AudioRecord.getMinBufferSize(
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        check(size > 0) { "UNSUPPORTED" }
        val mic =
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(size * 3, 16000),
            )
        try {
            check(op == id)
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val deadline = SystemClock.elapsedRealtime() + 9500
            var position = 0
            while (position < dst.size) {
                check(op == id)
                check(manager.mode == AudioManager.MODE_NORMAL) { "BUSY" }
                check(SystemClock.elapsedRealtime() < deadline) { "NO_SIGNAL" }
                val count =
                    mic.read(dst, position, dst.size - position, AudioRecord.READ_NON_BLOCKING)
                check(count >= 0) { "NO_SIGNAL" }
                if (count == 0) Thread.sleep(15) else position += count
            }
        } finally {
            runCatching { mic.stop() }
            mic.release()
        }
    }

    @Synchronized
    fun cancel(id: String? = null) {
        if (id != null && id != op) return
        op = null
        segments.clear()
        state = "idle"
        error = ""
    }

    fun commit(id: String): JSONObject {
        val template =
            synchronized(this) {
                check(!running && op == id && state == "ready") { "STALE" }
                state = "saving"
                segments.template()
            }
        try {
            vault.write(audio.hash, template) { op == id }
            synchronized(this) { invalid = false }
            reload()
        } catch (e: Exception) {
            error("KEYSTORE_UNAVAILABLE")
        } finally {
            template.fill(0f)
            cancel(id)
        }
        return status()
    }

    fun change(action: String): JSONObject {
        check(action in setOf("pause", "resume", "delete"))
        if (action == "resume")
            check(!busy && !invalid && vault.status().getLong("verified") > 0) { "STALE" }
        else cancel()
        matcher.clear()
        clearMetrics()
        if (action == "delete") {
            vault.delete()
            synchronized(this) { invalid = false }
        } else {
            vault.enable(action == "resume")
            if (action == "resume") reload()
        }
        return status()
    }
}
