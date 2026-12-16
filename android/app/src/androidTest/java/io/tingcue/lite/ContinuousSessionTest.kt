// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

/**
 * Synthetic PCM only. By default run as fast as the AAC writer permits. Use -e pacedMeeting true to
 * pace reads against Android elapsedRealtime for a separate 30-minute soak. Neither mode opens a
 * physical microphone or calls a provider. A label is returned only for a complete waveform.
 */
class ContinuousSessionTest {
    @Test
    fun thirtyMinutesFromPumpThroughSqliteIncludingTheLastIncompleteBlock() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val paced = InstrumentationRegistry.getArguments().getString("pacedMeeting") == "true"
        val ctx = ins.targetContext
        val name = "soak-${UUID.randomUUID()}.db"
        var db = Library(ctx, name)
        val id = db.start("QA", "zh")
        val dir = db.audioDir(id)
        db.beginRecording(id)
        val original = ins.context.assets.open("budget-question.pcm").use { it.readBytes() }
        val samples = ByteBuffer.wrap(original).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val full = ShortArray(samples.remaining()) { samples.get() }
        // Preserve even the sub-floor tail. Cutting at a level threshold would turn a
        // natural decay into an abrupt transition to over six seconds of digital zeros.
        val phrase = full.copyOf(full.indexOfLast { it.toInt() != 0 } + 1)
        val starts = listOf(recordingRate) + (1..180).map { (10 * it - 2) * recordingRate }
        val limit = starts.last() + phrase.size
        val marker = phrase.size / 2
        val count = starts.size
        val got = AtomicIntegerArray(count)
        val errors = ConcurrentLinkedQueue<String>()
        val lastStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val archives = AtomicInteger()
        val results = mutableListOf<String>()
        val pool = liveWorkers(2)
        val screens = liveWorkers(4)
        val main = Executors.newSingleThreadExecutor()
        val writes = Executors.newSingleThreadExecutor()
        fun label(n: Int) = "QA-${n + 1}"
        fun recognize(pcm: ByteArray, token: Generation): String {
            val raw = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            check(raw.remaining() >= phrase.size)
            val n = raw[marker].toInt() - 10000
            check(n in starts.indices)
            for (i in phrase.indices) if (i != marker) check(phrase[i] == raw[i])
            for (i in phrase.size until raw.remaining()) check(raw[i].toInt() == 0)
            got.incrementAndGet(n)
            if (n == count - 1) {
                lastStarted.countDown()
                check(release.await(6, TimeUnit.SECONDS))
            }
            check(!token.cancelled)
            return label(n)
        }
        val pipe =
            CloudTranscript(
                db,
                id,
                writes,
                pool,
                main,
                ::recognize,
                { archives.incrementAndGet() },
                screens,
            )
        val early = EarlyTranscript(pool, ::recognize)
        val clock = SystemClock.elapsedRealtime()
        var turns = 0
        val events =
            object : CaptureEvents {
                override fun ready() {}

                override fun onset() {
                    main.execute { pipe.nextSpeech() }
                }

                override fun decoderGap(start: Long, count: Long) = fail("decoder gap at $start")

                override fun final(
                    end: Long,
                    continued: Boolean,
                    pcm: ByteArray,
                    range: LongRange,
                ) {
                    val n = turns++
                    assertFalse(continued)
                    assertTrue("Turn $n missing onset", range.first <= starts[n])
                    assertTrue("Turn $n missing tail", range.last + 1 >= starts[n] + phrase.size)
                    val ticket = early.take(false)
                    main.execute {
                        pipe.appendRoom(
                            "",
                            pcm,
                            range,
                            { TurnAction.NOTE },
                            { errors.add("$n:$it") },
                            early = ticket,
                            liveTurn = n + 1,
                        ) { text, _, action ->
                            if (action != TurnAction.NOTE || text != label(n)) errors.add("turn $n")
                            results.add(text)
                        }
                    }
                    if (n == 0 || n % 30 == 0) {
                        ins.sendStatus(
                            2,
                            Bundle().apply {
                                putString(
                                    "stream",
                                    "paced=$paced marker=$n sample=${starts[n]} elapsedMs=${SystemClock.elapsedRealtime() - clock}\n",
                                )
                            },
                        )
                    }
                }
            }
        val capture = Capture(ctx, events).apply { earlyTranscript = early }
        val ahead = Semaphore(2)
        var saved = -1L
        var state = ""
        val writer =
            RecordingWriter(
                dir,
                { part ->
                    db.segment(id, part)
                    ahead.release()
                },
                { status, total ->
                    db.finishRecording(id, status, capture.health.bookmarks(total))
                    saved = total
                    state = status
                },
            )
        val frames = InputFrames({ data, n -> check(writer.offer(data, n)) })
        var cursor = 0
        var next = 0
        var received = 0L
        val watchdog = InputWatchdog()
        capture.health.opened(clock)
        val pump = FutureTask {
            MicPump()
                .run(
                    stopped = { cursor >= limit - 123 },
                    read = { data, at ->
                        // Throttle only the accelerated fixture. The paced run never waits for the
                        // writer.
                        if (!paced && cursor % segmentSamples == 0)
                            check(ahead.tryAcquire(15, TimeUnit.SECONDS))
                        val end = if (cursor < limit - 123) limit - 123 else limit
                        val size = minOf(end - cursor, data.size - at)
                        if (paced) {
                            val due = clock + (cursor + size) / 16L
                            val delay = due - SystemClock.elapsedRealtime()
                            if (delay > 0) Thread.sleep(delay)
                        }
                        data.fill(0, at, at + size)
                        if (next < count && cursor + size > starts[next]) {
                            val offset = starts[next]
                            val lo = maxOf(cursor, offset)
                            val hi = minOf(cursor + size, offset + phrase.size)
                            phrase.copyInto(data, at + lo - cursor, lo - offset, hi - offset)
                            if (offset + marker in lo until hi)
                                data[at + offset + marker - cursor] = (10000 + next).toShort()
                            if (hi == offset + phrase.size) next++
                        }
                        cursor += size
                        size
                    },
                    restricted = { false },
                    emit = { data, n, at ->
                        received += n
                        val restart = watchdog.shouldRestart(data, n, at) { false }
                        capture.health.read(
                            received,
                            watchdog.silentSamples,
                            at,
                            watchdog.nearSilent,
                        )
                        frames.push(data, n, at)
                        restart
                    },
                    cut = { fail("unexpected cut") },
                    reopen = { fail("unexpected reopen") },
                )
        }
        val reader = thread(name = "synthetic-mic") { pump.run() }
        try {
            capture.decodeFrames { frames.next { pump.isDone } }
            pump.get()
            val elapsed = SystemClock.elapsedRealtime() - clock
            if (paced) assertTrue(elapsed >= 1800000L)
            assertEquals(limit.toLong(), received)
            assertEquals(count, turns)
            db.checkpoint(id, received)
            writer.finish()
            assertEquals("ready", state)
            assertEquals(received, saved)
            assertTrue("last ASR did not start: $errors", lastStarted.await(5, TimeUnit.SECONDS))
            main
                .submit {
                    pipe.close { success ->
                        if (!success) errors.add("drain")
                        drained.countDown()
                    }
                    pipe.close { errors.add("duplicate close") }
                }
                .get(5, TimeUnit.SECONDS)
            assertEquals(0, archives.get())
            release.countDown()
            assertTrue(drained.await(10, TimeUnit.SECONDS))
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(1, archives.get())
            assertEquals(count, results.size)
            for (i in starts.indices) assertEquals("requests at $i", 1, got[i])
            db.close()
            db = Library(ctx, name)
            assertEquals(starts.indices.map(::label), db.pending().single().text.lines())
            val ranges =
                db.readRows(
                    "SELECT start_sample,end_sample FROM turns WHERE meeting=? ORDER BY n",
                    id,
                ) {
                    it.getLong(0) until it.getLong(1)
                }
            assertEquals(count, ranges.size)
            for (i in starts.indices) {
                assertTrue(starts[i].toLong() in ranges[i])
                assertTrue((starts[i] + phrase.size - 1).toLong() in ranges[i])
                if (i > 0) assertTrue(ranges[i].first > ranges[i - 1].last)
            }
            assertEquals(received - 1, ranges.last().last)
            val parts = db.parts(id)
            assertEquals(61, parts.size)
            assertEquals(saved, parts.sumOf { it.count.toLong() })
            assertTrue(dir.list()!!.none { it.endsWith(".part") || it.endsWith(".tail") })
            for ((i, part) in parts.withIndex()) {
                assertEquals(i * segmentSamples.toLong(), part.start)
                assertTrue(part.file.length() > 0)
                if (i % 10 == 0 || i % 10 == 9) {
                    val voiced = AudioContinuityTest().decodedVoicedMs(part.file)
                    assertTrue("no speech in part $i", voiced >= 1400)
                }
            }
            ins.sendStatus(
                2,
                Bundle().apply {
                    putString(
                        "stream",
                        "paced=$paced elapsedMs=$elapsed samples=$received saved=$saved parts=${parts.size} turns=$turns archives=${archives.get()} health=${capture.health.metrics()}\n",
                    )
                },
            )
            db.deleteAudio(id)
            assertFalse(dir.exists())
        } finally {
            release.countDown()
            reader.interrupt()
            reader.join(5000)
            if (saved < 0) writer.finish()
            for (worker in listOf(pool, screens, main, writes)) {
                worker.shutdownNow()
                worker.awaitTermination(5, TimeUnit.SECONDS)
            }
            db.close()
            ctx.deleteDatabase(name)
            dir.parentFile?.deleteRecursively()
        }
    }
}
