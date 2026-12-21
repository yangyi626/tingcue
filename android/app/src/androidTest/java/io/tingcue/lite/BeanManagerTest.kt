// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

internal class BeanManagerTest : DeliveryFixture() {
    private val monitor = BeanMonitor()

    @Test
    fun recordingSourceSurvivesRestartAndRespectsLegacy() {
        val old = meeting().first
        db.exec("INSERT INTO recordings VALUES(?,'ready')", old)
        val bean = meeting().first
        val phone = meeting().first
        for (id in listOf(bean, phone)) {
            db.beginRecording(id, id == bean)
            db.recordingStatus(id, "ready")
        }
        restart()
        fun recording(id: String) = db.readMeeting(id)!!.getJSONObject("recording")
        assertTrue(recording(old).isNull("source"))
        assertEquals("bean", recording(bean).getString("source"))
        assertEquals("phone", recording(phone).getString("source"))
        db.deleteAudio(bean)
        assertTrue(recording(bean).isNull("source"))
    }

    @Test
    fun statsAndPrivacy() {
        monitor.begin("mic")
        monitor.frame(3, -54, 500, 1)
        repeat(60) { monitor.level(shortArrayOf(0, 0)) }
        val before = monitor.snapshot(600)
        assertEquals(-54, before.getInt("rssi"))
        assertTrue(monitor.snapshot(8000).isNull("rssi"))
        assertEquals(3, before.getInt("lost"))
        assertEquals(0, before.getInt("peak"))
        assertEquals(48, before.getJSONArray("levels").length())
        monitor.level(shortArrayOf(5000, -5000))
        assertTrue(monitor.snapshot().getInt("peak") > 50)
        monitor.clear()
        assertEquals(0, monitor.snapshot().getJSONArray("levels").length())
    }

    @Test
    fun recoveryIsBoundedAndOnlyAfterVerifiedAudio() {
        for ((reason, enabled, valid, expected) in
            listOf(
                Case("beanPair", true, true, 1),
                Case("beanProtocol", true, true, 1),
                Case("beanLost", false, true, 1),
                Case("beanLost", true, false, 1),
                Case("beanLost", true, true, 4),
            )) {
            var clock = 0L
            var attempts = 0
            assertThrows(IllegalStateException::class.java) {
                runBeanSession(
                    monitor,
                    enabled,
                    { false },
                    { fail() },
                    { clock },
                    { clock += it },
                ) { _, approved ->
                    if (++attempts == 1 && valid) approved()
                    error(reason)
                }
            }
            assertEquals(expected, attempts)
        }
    }

    private data class Case(
        val reason: String,
        val enabled: Boolean,
        val valid: Boolean,
        val expected: Int,
    )

    @Test
    fun cancellationAndTimeout() {
        for (userStop in listOf(true, false)) {
            var clock = 0L
            var n = 0
            var gaps = 0
            val result = runCatching {
                runBeanSession(
                    monitor,
                    true,
                    { userStop && clock >= 100 },
                    { gaps++ },
                    { clock },
                    { clock += it },
                ) { cancel, approved ->
                    if (++n == 1) {
                        approved()
                        error("beanLost")
                    }
                    while (!cancel()) clock += 100
                }
            }
            assertEquals(userStop, result.isSuccess)
            assertEquals(if (userStop) 1 else 0, gaps)
            assertEquals(if (userStop) 1 else 2, n)
            assertTrue(clock < 15150)
        }
    }

    @Test
    fun reconnectAndGap() {
        var calls = 0
        var gaps = 0
        var clock = 0L
        runBeanSession(monitor, true, { false }, { gaps++ }, { clock }, { clock += it }) {
            _,
            approved ->
            approved()
            if (++calls == 1) error("beanLost")
        }
        assertEquals(2, calls)
        assertEquals(1, gaps)
        assertEquals("idle", monitor.snapshot().getString("state"))
    }

    private fun virtual() {
        assumeTrue(
            InstrumentationRegistry.getArguments().getString("managerNetsim") == "1" &&
                Build.HARDWARE in listOf("ranchu", "goldfish")
        )
    }

    @Test
    fun virtualMic() {
        virtual()
        monitor.begin("mic")
        assertEquals("beanMicOk", checkBeanMic(app, "00".repeat(16), monitor) { false })
        assertTrue(monitor.snapshot().getInt("received") >= 300)
    }

    @Test
    fun virtualReconnect() {
        virtual()
        var samples = 0
        var gaps = 0
        val stopped = { samples >= 402 * 320 }
        val gap = {
            gaps++
            Unit
        }
        runBeanSession(monitor, true, stopped, gap) { cancel, authenticated ->
            BeanInput(app, cancel).run(
                "00".repeat(16),
                gap = gap,
                monitor = monitor,
                authenticated = authenticated,
            ) { pcm, _ ->
                samples += pcm.size
            }
        }
        val stats = monitor.snapshot()
        assertEquals(2, gaps)
        val link = monitor.report()
        assertEquals(1, link.getInt("outages"))
        assertTrue(link.getLong("longestMs") > 0)
        assertEquals(2, link.getInt("gapCount"))
        assertEquals(1, stats.getInt("lost"))
        assertTrue(stats.getInt("retries") in 1..3)
        assertEquals(samples, stats.getInt("received") * 320)
        assertTrue(stats.getInt("peak") > 50)
    }
}
