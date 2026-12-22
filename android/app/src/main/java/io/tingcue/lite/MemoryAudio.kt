// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

internal fun Library.createMemoryAudio() {
    exec(
        """CREATE TABLE mc_audio(
        n INTEGER PRIMARY KEY REFERENCES turn_attribution(n) ON DELETE CASCADE,
        revision INTEGER NOT NULL,doc TEXT NOT NULL REFERENCES docs(id) ON DELETE CASCADE,
        version INTEGER NOT NULL,first INTEGER NOT NULL,stop INTEGER NOT NULL,clock TEXT NOT NULL)"""
    )
    exec("CREATE INDEX mc_audio_doc ON mc_audio(doc)")
    exec(
        """CREATE TRIGGER mc_audio_invalid AFTER UPDATE OF body,updated,enabled ON docs
        WHEN old.body<>new.body OR old.updated<>new.updated OR old.enabled<>new.enabled
        BEGIN DELETE FROM mc_audio WHERE doc=old.id; END"""
    )
}

// Preserve only native coordinates from the initial archive. Edited summaries and imports
// cannot create indexes. Repair is available only in pure recording mode.
internal fun Library.archiveMemoryAudio(doc: String, version: Long) {
    exec(
        """INSERT INTO mc_audio
        SELECT t.n,a.revision,t.meeting,?,t.start_sample,t.end_sample,
            CASE WHEN i.source='bean' AND c.scene='recording' THEN 'BEAN_FILE' ELSE 'FILE' END
        FROM turns t JOIN turn_attribution a ON a.n=t.n
        JOIN recording_inputs i ON i.meeting=t.meeting
        JOIN meeting_context c ON c.meeting=t.meeting
        WHERE t.meeting=? AND t.role='room' AND a.revision=1 AND a.quality='clear'
        AND a.origin<>'manual' AND i.source IN ('bean','phone') AND t.start_sample>=0
        AND t.end_sample>t.start_sample""",
        version.toString(),
        doc,
    )
}

/** A summary or a copied document cannot borrow a neighbouring turn's audio. */
internal fun Library.locateQuote(
    ref: EvidenceRef,
    text: String,
    stale: () -> Boolean,
): AudioRange? {
    val doc = ref.docId
    val locator =
        RecordingLocator(
            { source ->
                val matches =
                    rows(
                        """SELECT t.start_sample,t.end_sample,x.clock FROM turns t
            JOIN mc_audio x ON x.n=t.n AND x.first=t.start_sample AND x.stop=t.end_sample AND x.doc=t.meeting
            JOIN recordings r ON r.meeting=t.meeting AND r.status IN ('ready','interrupted')
            JOIN recording_inputs i ON i.meeting=t.meeting
            JOIN meetings m ON m.id=t.meeting AND m.state='archived'
            JOIN mc_source s ON s.doc=m.id AND s.version=x.version AND s.version=? AND s.root=? AND s.blocked=0
            JOIN docs d ON d.id=s.doc AND d.updated=s.version AND d.enabled=1
            JOIN mc_grant g ON g.doc=s.doc AND g.version=s.version AND g.project=s.project
            JOIN mc_profile p ON p.selected=g.project AND p.enabled=1
            JOIN turn_attribution a ON a.n=t.n AND a.revision=x.revision AND a.revision=1 AND a.quality='clear' AND a.origin<>'manual'
            WHERE t.meeting=? AND t.role='room' AND t.body=? AND t.start_sample>=0 AND t.end_sample>t.start_sample""",
                        ref.sourceVersion.toString(),
                        ref.rootId,
                        doc,
                        text,
                    ) {
                        AudioRange(doc, it.getLong(0), it.getLong(1)) to it.getText(2)
                    }
                matches.singleOrNull()?.let { (position, input) ->
                    val clock =
                        when (input) {
                            "FILE" -> RecordingClock.FILE
                            "BEAN_FILE" -> RecordingClock.BEAN_FILE
                            else -> return@let null
                        }
                    RecordingBinding(
                        source,
                        position,
                        parts(doc),
                        clock,
                        rows("SELECT sample FROM recording_gaps WHERE meeting=?", doc) {
                            it.getLong(0)
                        },
                        rows("SELECT sample,stop,kind FROM recording_quiet WHERE meeting=?", doc) {
                            QuietSpan(
                                it.getLong(0),
                                it.getLong(1),
                                it.getText(2) == "DIGITAL_SILENCE",
                            )
                        },
                    )
                }
            },
            { stale() },
        )
    return locator.locate(ref)
}
