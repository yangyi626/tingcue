// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.Context
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

internal class RecordingQualityTest : DeliveryFixture() {
    @Test
    fun boundariesAndPartialWindows() {
        val q = RecordingQuality()
        assertTrue(q.report().isNull("rms"))
        q.add(ShortArray(319))
        q.add(shortArrayOf(0, Short.MIN_VALUE, Short.MAX_VALUE, 4), 3)
        val a = q.report()
        assertEquals(322, a.getInt("samples"))
        assertEquals(320, a.getInt("quiet"))
        assertEquals(2, a.getInt("clipped"))
        assertTrue(a.isNull("floor"))
        assertEquals(a.toString(), q.report().toString())
        val signal = RecordingQuality()
        signal.add(ShortArray(1600))
        signal.add(ShortArray(14400) { 16384 })
        assertEquals(-96, signal.report().getInt("floor"))
        assertEquals(-6, signal.report().getInt("rms"))
    }

    @Test
    fun eightHoursAcceleratedWithLossRetriesAndTerminalGap() {
        val q = RecordingQuality()
        val m = BeanMonitor()
        m.begin("capture")
        val block = ShortArray(320) { 2000 }
        val frames = 8 * 3600 * 50
        repeat(frames) { i ->
            if (i == 1500) {
                m.disconnected()
                m.retry()
                m.disconnected()
                m.retry()
            }
            val at = i * 20L + (if (i >= 1500) 2300L else 0L)
            m.frame(if (i == 99) 3 else 0, if (i < 100) -40 else -60, at / 2000 * 2000, 1, at)
            q.add(block)
        }
        m.disconnected()
        m.finish()
        val link = m.report()
        assertEquals(frames, link.getInt("received"))
        assertEquals(2, link.getInt("outages"))
        assertEquals(2, link.getInt("retries"))
        assertEquals(3, link.getInt("lost"))
        assertEquals(-60, link.getInt("weakest"))
        val gaps = link.getJSONArray("gaps")
        assertEquals(3, gaps.length())
        assertEquals(99 * 320, gaps.getJSONObject(0).getInt("sample"))
        assertEquals(60, gaps.getJSONObject(0).getInt("ms"))
        assertEquals(2320, gaps.getJSONObject(1).getInt("ms"))
        assertTrue(gaps.getJSONObject(2).isNull("ms"))
        assertEquals(460800000L, q.report().getLong("samples"))
        assertEquals(-24, q.report().getInt("rms"))
        assertEquals(0, q.report().getInt("quiet"))
        m.begin("capture")
        assertTrue(m.report().isNull("rssi"))
        repeat(500) { m.frame(1, null, 0, 1) }
        assertEquals(128, m.report().getJSONArray("gaps").length())
        assertEquals(500, m.report().getInt("gapCount"))
        assertEquals(3, gaps.length())
    }

    @Test
    fun boundedLocalChecksWithoutWaveformOrRawError() {
        val prefs = app.getSharedPreferences("qc-" + UUID.randomUUID(), Context.MODE_PRIVATE)
        val store = BeanHistory(prefs)
        val m = BeanMonitor()
        m.begin("mic")
        m.frame(0, -62, 10, 1)
        m.level(ShortArray(320) { 1234 })
        repeat(12) { store.save(m, "beanMicOk") }
        store.save(m, "untrusted-private-data")
        val saved = BeanHistory(prefs).read()
        assertEquals(10, saved.length())
        assertEquals("failed", saved.getJSONObject(0).getString("result"))
        assertFalse(saved.toString().contains("untrusted"))
        assertFalse(saved.toString().contains("levels"))
        assertEquals(320, saved.getJSONObject(1).getJSONObject("audio").getInt("samples"))
        store.clear()
        assertEquals(0, store.read().length())
        m.begin("tone")
        store.save(m, "beanOk")
        assertTrue(store.read().getJSONObject(0).isNull("audio"))
        store.clear()
    }

    @Test
    fun reportFollowsSavedFileAcrossRestartAndDeletion() {
        val id = meeting().first
        db.beginRecording(id, true)
        val q = RecordingQuality()
        val writer =
            RecordingWriter(
                db.audioDir(id),
                { db.segment(id, it) },
                { status, _ ->
                    db.finishRecording(
                        id,
                        status,
                        emptyList(),
                        q.report().put("link", BeanMonitor().report()),
                    )
                },
                q,
            )
        assertTrue(writer.offer(ShortArray(480003) { 1100 }, 480003))
        writer.finish()
        restart()
        fun recording() = db.readMeeting(id)!!.getJSONObject("recording")
        val audio = recording()
        assertEquals(480003, audio.getInt("samples"))
        assertEquals(480003, audio.getJSONObject("quality").getInt("samples"))
        db.deleteAudio(id)
        assertTrue(recording().isNull("quality"))
    }
}
