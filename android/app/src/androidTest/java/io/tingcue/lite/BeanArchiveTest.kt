// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test

class BeanArchiveTest {
    @Test
    fun stopCannotCertifyUnobservedSamples() {
        val monitor = BeanMonitor()
        var samples = 0
        val session = BeanRepair(monitor, {}) { pcm, _ -> samples += pcm.size }
        session.accept(0, ShortArray(320), false, 0, null, 0)
        session.freeze()
        assertFalse(session.accept(1, ShortArray(320), true, 45, null, 0))
        session.end(2)
        session.finish()
        assertEquals(320, samples)
        assertTrue(monitor.report().getBoolean("unknownTail"))
    }

    @Test
    fun delayedOriginalRepairsOnce() {
        val monitor = BeanMonitor()
        val session = BeanRepair(monitor, { fail() }) { _, _ -> }
        for (i in listOf(0, 2, 1, 1)) {
            session.accept(i, ShortArray(320), false, 100, null, 0)
        }
        session.freeze()
        session.end(3)
        session.finish()
        val link = monitor.report()
        assertEquals(1, link.getInt("restored"))
        assertEquals(2, link.getInt("received"))
        assertEquals(1, link.getInt("lost"))
    }

    private fun inDirectory(test: (File) -> Unit) {
        val dir = File.createTempFile("bean-", ".tmp")
        check(dir.delete() && dir.mkdir())
        try {
            test(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun orderedArchiveHasIndependentTranscriptOffsets() = inDirectory { dir ->
        for (n in listOf(0, 1, 50, 100, 199, 200, 201, 750)) {
            val folder = File(dir, n.toString()).apply { mkdir() }
            val index = BeanIndex(folder)
            val monitor = BeanMonitor()
            val original = mutableListOf<Int>()
            var cuts = 0
            val live = BeanLive({ cuts++ }) { pcm, _ -> original.add(pcm.first().toInt()) }
            val saved = mutableListOf<Int>()
            val session =
                BeanRepair(monitor, {}, index, live) { pcm, _ -> saved.add(pcm.first().toInt()) }
            fun send(i: Int, repair: Boolean = false, stale: Boolean = false) =
                session.accept(i, ShortArray(320) { i.toShort() }, repair, 500, null, 0, stale)
            send(0)
            send(n + 1)
            assertEquals(listOf(0, n + 1), original)
            for (i in n downTo 1) {
                send(i, i % 2 == 0)
                assertFalse(send(i, true))
            }
            send(n + 2, stale = true)
            send(n + 3)
            session.freeze()
            assertFalse(send(n + 4))
            session.end(n + 4)
            session.finish()
            val lost = maxOf(n - 199, 0)
            assertEquals(listOf(0) + (lost + 1..n + 3).toList(), saved)
            assertEquals(listOf(0, n + 1, n + 3), original)
            assertEquals(if (n == 0) 1 else 2, cuts)
            assertEquals(lost, monitor.report().getInt("remaining"))
            assertEquals(n - lost + 1, monitor.report().getInt("restored"))
            assertEquals(0, monitor.report().getInt("pending"))
            assertEquals(0, index.durable)
            assertEquals(session.cursor, session.progress(true))
            val length = saved.size * 320L
            index.checkpoint(length)
            assertFalse(index.failed)
            assertEquals(if (lost == 0) saved.size else 1, index.durable)
            val spans = mutableListOf<BeanSpan>()
            var missing = 0
            assertEquals(
                length,
                BeanIndex.recover(
                    folder,
                    length,
                    { false },
                    { file, source, count ->
                        assertEquals(320, source)
                        assertEquals(320, file)
                        missing += count
                    },
                ) {
                    spans.add(it)
                },
            )
            assertEquals(lost * 320, missing)
            for ((file, id) in saved.withIndex()) {
                val position = spans.mapNotNull { it.forSource(id * 320 + 319) }.single()
                assertEquals(file * 320 + 319, position)
            }
            for (i in 1..lost) assertTrue(spans.none { it.forSource(i * 320) != null })
            for ((offset, id) in original.withIndex()) {
                val at = spans.mapNotNull { it.forTranscript(offset * 320 + 19) }.single()
                assertEquals(saved.indexOf(id) * 320 + 19, at)
            }
        }
    }

    @Test
    fun exactSegmentBoundariesAndShortStopSnapshot() = inDirectory { dir ->
        for (frames in listOf(1495, 1500, 1505)) for (tail in listOf(0, 1, 160, 319)) {
            val folder = File(dir, "$frames-$tail").apply { mkdir() }
            val index = BeanIndex(folder)
            val monitor = BeanMonitor()
            var count = 0L
            var calls = 0
            val live = BeanLive({ fail() }) { _, _ -> calls++ }
            val session =
                BeanRepair(monitor, { fail() }, index, live) { pcm, _ ->
                    assertEquals((count / 320).toInt(), pcm.first().toInt())
                    count += pcm.size
                }
            repeat(frames) { i ->
                val pcm = ShortArray(320) { i.toShort() }
                assertTrue(session.prefix(i, pcm.copyOf(160), i * 20L))
                session.accept(i, pcm, false, i * 20L + 10, null, 0)
                if (count == segmentSamples.toLong()) index.checkpoint(count)
            }
            if (tail != 0) session.prefix(frames, ShortArray(tail) { frames.toShort() }, 31000)
            session.freeze()
            assertFalse(session.prefix(frames + 1, ShortArray(10), 32000))
            assertFalse(session.accept(frames, ShortArray(320), false, 32000, null, 0))
            if (tail != 0) session.end(frames + 1, tail) else session.end(frames)
            session.finish()
            session.finish()
            assertEquals(frames * 320L + tail, count)
            assertEquals(frames, calls)
            assertFalse(monitor.report().getBoolean("unknownTail"))
            index.checkpoint(count)
            assertFalse(index.failed)
            assertEquals(count, BeanIndex.recover(folder, count, { false }) {})
        }
    }

    @Test
    fun restartTruncationFailureAndDeletionNeverAdvanceProgress() = inDirectory { dir ->
        val monitor = BeanMonitor()
        val index = BeanIndex(dir)
        var saved = 0L
        val session = BeanRepair(monitor, {}, index) { pcm, _ -> saved += pcm.size }
        assertThrows(IllegalStateException::class.java) {
            BeanRepair(monitor, {}, index) { _, _ -> fail() }
        }
        val pcm = ShortArray(320) { 40 }
        val tail = RecordingTail(dir)
        repeat(2) { batch ->
            repeat(25) { session.accept(batch * 25 + it, pcm, false, 0, null, 0) }
            assertEquals(batch * 25, index.durable)
            val synced = tail.preserve(0, ShortArray(saved.toInt()), saved.toInt(), sync = true)
            assertEquals(saved, synced.toLong())
            repeat(2) { index.checkpoint(synced.toLong()) }
            assertEquals((batch + 1) * 25, index.durable)
            assertEquals(session.cursor or (1 shl 21), session.progress(true))
            assertEquals(session.cursor, session.progress(false))
        }
        val file = dir.listFiles()!!.single { it.extension == "idx" }
        assertEquals(8000L, BeanIndex.recover(dir, 8000, { false }) {})
        assertEquals(0L, BeanIndex.recover(dir, saved, { true }) { fail() })
        val data = file.readBytes()
        for (damage in listOf("crc", "short")) {
            RandomAccessFile(file, "rw").use {
                it.write(data)
                if (damage == "short") it.setLength(data.size - 1L)
                else {
                    it.seek(data.size - 1L)
                    it.write(data.last().toInt() xor 1)
                }
            }
            repeat(2) { assertEquals(8000L, BeanIndex.recover(dir, saved, { false }) {}) }
        }
        val other = File(dir, "other").apply { mkdir() }
        file.copyTo(File(other, file.name))
        assertEquals(0L, BeanIndex.recover(other, saved, { false }) { fail() })
        val failure = BeanIndex(file)
        failure.offer(BeanSpan(0, 0, null, 320, false))
        failure.checkpoint(320)
        assertTrue(failure.failed)
        assertEquals(0, failure.durable)
        session.accept(51, pcm, false, 0, null, 0)
        index.revoke()
        assertFalse(session.accept(50, pcm, true, 0, null, 0))
        session.finish()
        assertEquals(16000L, saved)
        assertEquals(0, index.durable)
        assertTrue(session.token.all { it.toInt() == 0 })
        dir.deleteRecursively()
        index.checkpoint(32000)
        assertFalse(dir.exists())
    }

    @Test
    fun authenticatedPrefixCannotCrossSessionsOrReplaceFrozenTail() {
        val hello =
            ByteArray(14).apply {
                this[12] = 2
                this[13] = 3
            }
        var saved = 0
        val monitor = BeanMonitor()
        val session = BeanRepair(monitor, {}) { pcm, _ -> saved += pcm.size }
        val material = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val synthetic = material.joinToString("") { "%02x".format(it) }
        val channel = BeanRepairChannel(synthetic, hello, session)
        fun packet(
            counter: Int,
            kind: Int,
            id: Int,
            valid: Int = 0,
            owner: BeanRepair = session,
        ): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val iv = ByteArray(12).apply { this[8] = counter.toByte() }
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(material, "AES"),
                GCMParameterSpec(128, iv),
            )
            cipher.updateAAD(hello)
            cipher.updateAAD(owner.token)
            val raw =
                ByteBuffer.allocate(169)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .put(kind.toByte())
                    .putInt(id)
                    .putInt(valid)
                    .array()
            if (kind != 3) raw[8] = 1
            return byteArrayOf(counter.toByte(), 0, 0, 0) + cipher.doFinal(raw)
        }
        val first = packet(0, 4, 160 shl 21)
        val other = BeanRepair(BeanMonitor(), { fail() }) { _, _ -> fail() }
        val wrong = BeanRepairChannel(synthetic, hello, other)
        assertThrows(IllegalStateException::class.java) { wrong.receive(first, 1, null, 0) }
        assertFalse(other.started)
        assertTrue(channel.receive(first, 1, null, 0))
        assertFalse(channel.receive(first, 2, null, 0))
        session.freeze()
        assertFalse(channel.receive(packet(1, 2, 0), 3, null, 0))
        channel.receive(packet(2, 3, 1, 320), 4, null, 0)
        session.finish()
        assertEquals(160, saved)
        assertTrue(monitor.report().getBoolean("unknownTail"))
        for (version in listOf(0, 1, 9)) {
            assertThrows(IllegalStateException::class.java) {
                BeanRepairChannel(
                    synthetic,
                    hello.clone().apply { this[12] = version.toByte() },
                    other,
                )
            }
        }
        other.finish()

        val reordered = BeanMonitor()
        var liveFrames = 0
        var stored = 0
        val live = BeanLive({}) { _, _ -> liveFrames++ }
        val third = BeanRepair(reordered, { fail() }, live = live) { _, _ -> stored++ }
        val receiver = BeanRepairChannel(synthetic, hello, third)
        val delayed = packet(3, 1, 0, owner = third)
        assertTrue(receiver.receive(packet(4, 1, 1, owner = third), 5, null, 0))
        assertTrue(receiver.receive(delayed, 6, null, 0))
        assertFalse(receiver.receive(delayed, 7, null, 0))
        third.freeze()
        third.end(2)
        third.finish()
        assertEquals(2, stored)
        assertEquals(1, liveFrames)
        assertEquals(1, reordered.report().getInt("restored"))
    }

    @Test
    fun eightHoursOfNumberedFramesStayBoundedAndNeverReplayToLive() {
        val monitor = BeanMonitor()
        val quality = RecordingQuality()
        val frame = ShortArray(320) { 2000 }
        var liveFrames = 0
        var archived = 0
        var cuts = 0
        val live = BeanLive({ cuts++ }) { _, _ -> liveFrames++ }
        val session =
            BeanRepair(monitor, { fail() }, live = live) { pcm, _ ->
                assertEquals(archived.toShort(), pcm[0])
                quality.add(pcm)
                archived++
            }
        val frames = 8 * 3600 * 50
        repeat(frames) { i ->
            frame[0] = i.toShort()
            val replay = i % 1500 == 1
            session.accept(i, frame, replay, i * 20L, null, 0)
            if (replay) assertFalse(session.accept(i, frame, true, i * 20L, null, 0))
        }
        session.freeze()
        session.end(frames)
        session.finish()
        assertEquals(frames, archived)
        assertEquals(frames - 960, liveFrames)
        assertEquals(960, cuts)
        val report = monitor.report()
        assertEquals(960, report.getInt("repairCount"))
        assertEquals(128, report.getJSONArray("spans").length())
        assertEquals(0, report.getInt("remaining"))
        assertEquals(460800000L, quality.report().getLong("samples"))
    }

    @Test
    fun stopOrConflictingPacketsCannotFeedTheDecoder() {
        var stopped = false
        val live = BeanLive({ fail() }, { stopped }) { _, _ -> fail() }
        val session = BeanRepair(BeanMonitor(), {}, live = live) { _, _ -> }
        stopped = true
        session.accept(2, ShortArray(320), false, 0, null, 0)
        assertThrows(IllegalStateException::class.java) {
            session.accept(2, ShortArray(320) { 1 }, true, 0, null, 0)
        }
        session.freeze()
        session.accept(1, ShortArray(320), false, 0, null, 0)
        session.finish()
    }

    @Test
    fun writerAcknowledgesOnlyTheRecoverableHalfSecondThenHonorsRevocation() = inDirectory { dir ->
        var status = ""
        val writer = RecordingWriter(dir, { fail() }, { state, _ -> status = state })
        val index = writer.beginBeanArchive()
        val session =
            BeanRepair(BeanMonitor(), { fail() }, index) { pcm, _ ->
                check(writer.offer(pcm, pcm.size))
            }
        try {
            repeat(24) { session.accept(it, ShortArray(320), false, 0, null, 0) }
            assertEquals(0, index.durable)
            repeat(2) { session.accept(24 + it, ShortArray(320), false, 0, null, 0) }
            val until = System.nanoTime() + 3000000000L
            while (index.durable == 0 && System.nanoTime() < until) Thread.sleep(10)
            assertEquals(25, index.durable)
            assertEquals(26 or (2 shl 21), session.progress(true))
            assertEquals(8000L, BeanIndex.recover(dir, 8320L, { false }) {})
        } finally {
            index.revoke()
            session.finish()
            writer.finish()
        }
        assertEquals("interrupted", status)
        assertFalse(writer.offer(ShortArray(320), 320))
    }

    @Test
    fun queueSaturationDisablesAckWithoutBlockingLiveFrames() = inDirectory { dir ->
        val index = BeanIndex(dir)
        var seen = 0
        val live = BeanLive({ fail() }) { _, _ -> seen++ }
        val session = BeanRepair(BeanMonitor(), { fail() }, index, live) { _, _ -> }
        repeat(9100) { session.accept(it, ShortArray(320), false, 0, null, 0) }
        session.freeze()
        session.end(9100)
        session.finish()
        assertTrue(index.failed)
        assertEquals(0, index.durable)
        assertEquals(9100, seen)
        assertTrue(dir.list()!!.isEmpty())
    }
}
