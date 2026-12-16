// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.media.AudioAttributes
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** No microphone, remote server or real credentials. Hold requests inside the HTTP client. */
class LiveConsentTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "withdraw-${UUID.randomUUID()}.db"
    private val credentials = Credentials(ctx, name)
    private var db = Library(ctx, name)
    private val store
        get() = PersonalStore(ctx, db, java.io.File(ctx.cacheDir, name))

    private val fence = ContextFence()
    private val worker = Executors.newSingleThreadExecutor()
    private val question = "预算减半，先保什么？"
    private val role = "负责试点交付"
    private val style = "汇报先给结论"
    private val project = "蓝鹭"

    @After
    fun close() {
        worker.shutdownNow()
        credentials.erase()
        db.close()
        ctx.deleteDatabase(name)
    }

    private fun op() =
        obj(
            "opId" to UUID.randomUUID().toString(),
            "expectedRevision" to store.get().getLong("revision"),
        )

    private fun consent(feature: String, enabled: Boolean) {
        store.save(op().put("feature", feature).put("enabled", enabled), true)
    }

    private fun profile() {
        store.save(
            op().put("fields", obj("role" to role)).put("shared", JSONArray(listOf("role"))),
            false,
        )
        consent("profile", true)
        db.editPreference("", style, scene = "briefing", lang = "zh")
    }

    private fun input(pin: String = "") =
        cueEvidence(
                question,
                "briefing",
                project,
                "",
                "",
                db.search(question, project, pin),
                0,
                db.personalContext("briefing", "zh", project, pin),
            )
            .input

    private fun waitFor(signal: CountDownLatch) = assertTrue(signal.await(4, TimeUnit.SECONDS))

    @Test
    fun jointRequestIsCancelledWithoutRescreenAndNextQuestionIsNeutral() {
        profile()
        credentials.save("offline-placeholder")
        val arrived = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val bodies = mutableListOf<String>()
        lateinit var first: Call
        val http =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val buffer = Buffer()
                    chain.request().body!!.writeTo(buffer)
                    bodies.add(buffer.readUtf8())
                    if (bodies.size == 1) {
                        first = chain.call()
                        arrived.countDown()
                        waitFor(resume)
                    }
                    val event =
                        """{"choices":[{"delta":{"content":"REPLY|先保交付流程。"},"finish_reason":"stop"}]}"""
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("ok")
                        .body("data: $event\n\ndata: [DONE]\n\n".toResponseBody())
                        .build()
                }
                .build()
        val agent = Agent(credentials, http)
        fun classify(epoch: Long): TurnAction {
            val metrics = TurnMetrics(0L)
            val decision = fence.decide(epoch, agent, input(), "zh", metrics, emptyList())
            return TurnRouting.decide(
                agent,
                obj("utterance" to question),
                "zh",
                metrics,
                decision,
                true,
                false,
            ) {
                fail("unexpected review")
            }
        }
        val old = fence.version
        val pending = worker.submit<TurnAction> { classify(old) }
        try {
            waitFor(arrived)
            assertTrue(role in bodies.single() && style in bodies.single())
            fence.begin()
            assertTrue("transport still live before disk write", first.isCanceled())
            consent("paused", true)
            fence.finish("paused", true)
        } finally {
            resume.countDown()
        }
        assertEquals(TurnAction.PARTIAL, pending.get(4, TimeUnit.SECONDS))
        assertEquals(TurnAction.PARTIAL, classify(old))
        assertEquals(1, bodies.size)
        assertEquals(TurnAction.REPLY, classify(fence.version))
        assertEquals(2, bodies.size)
        assertFalse(role in bodies.last() || style in bodies.last())
        assertTrue(question in bodies.last())
    }

    @Test
    fun staleSuccessAndDelayedBindingCannotSurviveDisableAndReenable() {
        val delayed = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val token = Generation()
        val old = fence.version
        val pending =
            worker.submit<String?> {
                fence.request(old, token) {
                    delayed.countDown()
                    waitFor(resume)
                    val call =
                        OkHttpClient()
                            .newCall(
                                okhttp3.Request.Builder().url("https://example.invalid").build()
                            )
                    it.bind(call)
                    assertTrue(call.isCanceled())
                    "old"
                }
            }
        try {
            waitFor(delayed)
            repeat(2) {
                fence.begin()
                fence.finish("profile", true)
            }
            assertTrue(token.cancelled)
        } finally {
            resume.countDown()
        }
        assertNull(pending.get(4, TimeUnit.SECONDS))
        assertNull(fence.request<String>(old) { error("resend") })
        assertEquals("new", fence.request(fence.version) { "new" })
    }

    @Test
    fun queuedAudioCannotStartAfterWithdrawEvenBeforeStopRuns() {
        val pickup = CountDownLatch(1)
        val release = CountDownLatch(1)
        val callbacks = AtomicInteger()
        val requests = AtomicInteger()
        val voice =
            DeepSeekSpeech(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
            ) { _, _ ->
                requests.incrementAndGet()
                throw java.io.IOException("offline")
            }
        val epoch = fence.version
        val rejected = CountDownLatch(1)
        voice.speak(
            "old",
            { callbacks.incrementAndGet() },
            pickup = { _, _ ->
                pickup.countDown()
                waitFor(release)
                null
            },
            authorized = { fence.current(epoch).also { if (!it) rejected.countDown() } },
        ) {
            callbacks.incrementAndGet()
        }
        try {
            waitFor(pickup)
            fence.begin()
            fence.finish("paused", true)
        } finally {
            release.countDown()
        }
        waitFor(rejected)
        val done = CountDownLatch(1)
        // Drain the single playback worker with a fresh, ordinary request.
        voice.speak("new", { fail() }) { done.countDown() }
        waitFor(done)
        assertEquals(1, requests.get())
        assertEquals(0, callbacks.get())
        assertFalse(voice.isPlaying())
    }

    @Test
    fun interruptionRetiresThePlayerAndDoesNotPermanentlySuppressFutureSpeech() {
        val log = TurnDiagnostics(true, false)
        val trace = log.capture(1, 16000, 0, false, 100)
        val window = PlaybackWindow()
        log.show(1, obj())
        trace.started(CueOutput.BLUETOOTH)
        window.started("回答一段示例发言", 1000L)
        assertFalse(log.cancelPendingSpeech())
        log.interruptSpeech()
        window.finished(1200L)
        trace.finished(null)
        window.finished(3000L)
        assertEquals("REPLACED", trace.result())
        assertTrue(window.overlapping(1300L, 1500L).isNotEmpty())
        assertEquals("", window.overlapping(1700L, 2000L))
    }

    @Test
    fun pilotFactAndStyleAreIndependentlyRevocableAcrossRestart() {
        profile()
        val agent = Agent(credentials)
        val fact = "离线验票"
        val pin =
            db.addDocument(
                UUID.randomUUID().toString(),
                "试点范围",
                "note",
                listOf("蓝鹭项目一期优先离线验票。"),
                project,
            )
        fun checkWire(hasFact: Boolean, hasStyle: Boolean) {
            for (task in listOf("live", "cue")) {
                val wire =
                    agent.generationBody(task, input(if (hasFact) pin else ""), "zh").toString()
                assertTrue(role in wire)
                assertEquals(hasFact, fact in wire)
                assertEquals(hasStyle, style in wire)
            }
        }
        checkWire(true, true)
        db.delete(pin)
        checkWire(false, true)
        db.editPreference(style, "")
        checkWire(false, false)
        db.close()
        db = Library(ctx, name)
        checkWire(false, false)
    }
}
