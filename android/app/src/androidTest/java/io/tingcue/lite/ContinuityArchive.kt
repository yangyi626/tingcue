// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.Context
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import org.junit.Assert.*

/**
 * Extra assertions for the offline long AudioRecord run. The fake provider returns only a checksum
 * of the synthetic PCM it received. Never synthesize a missing transcript.
 */
internal class ContinuityArchive(private val context: Context) : AutoCloseable {
    private val name = "mic-soak-${UUID.randomUUID()}.db"
    private var db = Library(context, name)
    private val id = db.start("QA", "zh").also { db.beginRecording(it) }
    val directory = db.audioDir(id)
    private val pool = liveWorkers(2)
    private val screens = liveWorkers(4)
    private val writes = Executors.newSingleThreadExecutor()
    private val main = Executors.newSingleThreadExecutor()
    private val archives = AtomicInteger()
    private val calls = AtomicInteger()
    private val failures = AtomicInteger()
    private val live = AtomicInteger()
    private val turns = mutableListOf<Pair<LongRange, String>>()

    private fun label(bytes: ByteArray) = "QA-" + CRC32().apply { update(bytes) }.value.toString(16)

    private val pipe =
        CloudTranscript(
            db,
            id,
            writes,
            pool,
            main,
            { pcm, _ ->
                calls.incrementAndGet()
                label(pcm)
            },
            { archives.incrementAndGet() },
            screens,
        )

    fun segment(part: AudioPart) = db.segment(id, part)

    fun speech(range: LongRange, pcm: ByteArray) {
        val expected = label(asrInput(pcm))
        turns.add(range to expected)
        val ordinal = turns.size
        main.execute {
            pipe.appendRoom(
                "",
                pcm,
                range,
                { TurnAction.NOTE },
                { failures.incrementAndGet() },
                liveTurn = ordinal,
            ) { text, cloud, action ->
                if (text == expected && cloud && action == TurnAction.NOTE) live.incrementAndGet()
                else failures.incrementAndGet()
            }
        }
    }

    fun verify(
        status: String,
        samples: Long,
        parts: List<AudioPart>,
        quiet: List<QuietSpan>,
        cuts: List<Long>,
    ) {
        db.checkpoint(id, samples)
        db.finishRecording(id, status, quiet)
        val done = CountDownLatch(1)
        main
            .submit {
                pipe.close { ok ->
                    if (!ok) failures.incrementAndGet()
                    done.countDown()
                }
                pipe.close { failures.incrementAndGet() }
            }
            .get(5, TimeUnit.SECONDS)
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertEquals(0, failures.get())
        assertEquals(1, archives.get())
        assertEquals(turns.size, calls.get())
        assertEquals(turns.size, live.get())
        db.close()
        db = Library(context, name)
        assertEquals(parts, db.parts(id))
        assertEquals(samples, parts.sumOf { it.count.toLong() })
        assertEquals(turns.map { it.second }, db.pending().single().text.lines())
        val saved =
            db.readRows(
                "SELECT start_sample,end_sample,body FROM turns WHERE meeting=? ORDER BY n",
                id,
            ) {
                (it.getLong(0) until it.getLong(1)) to it.getText(2)
            }
        assertEquals(turns, saved)
        val reopened = db.parts(id)
        val ranges =
            saved.mapIndexed { i, (range, _) ->
                val ref = EvidenceRef(id, id, 1, 0, turn = MemoryVersion("qa-$i", 1))
                val position = AudioRange(id, range.first, range.last + 1)
                val binding = RecordingBinding(ref, position, reopened, cuts = cuts, quiet = quiet)
                val result = RecordingLocator({ binding }, { false }).locate(ref)
                obj(
                    "from" to position.startSample,
                    "until" to position.endSample,
                    "located" to (result == position),
                )
            }
        java.io.File(context.cacheDir, "qa-locations.json").writeText(jsonList(ranges).toString())
        if (cuts.isEmpty() && quiet.none { it.zero })
            assertTrue(ranges.all { it.getBoolean("located") })
        android.util.Log.i(
            "CueContinuity",
            "verifiedTurns=${turns.size} calls=${calls.get()} archives=${archives.get()} parts=${parts.size} samples=$samples",
        )
    }

    override fun close() {
        for (worker in listOf(pool, screens, main, writes)) {
            worker.shutdownNow()
            worker.awaitTermination(5, TimeUnit.SECONDS)
        }
        db.close()
        context.deleteDatabase(name)
        directory.parentFile?.deleteRecursively()
    }
}
