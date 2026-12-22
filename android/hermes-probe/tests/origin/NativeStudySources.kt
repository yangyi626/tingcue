// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/** Installed only in the joint instrumentation source set alongside A's unmodified Kotlin. */
internal class NativeStudySources : StudySources {
    override fun connect() {
        HermesOrigins.resolve = Library::resolveStudyOrigin
    }

    override fun begin(db: Library, doc: String, pin: String) {
        db.transaction {
            if (
                db.rows(
                        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='mc_study_capture'"
                    ) {
                        true
                    }
                    .isEmpty()
            )
                db.migrateMemoryData()
            if (
                db.rows("SELECT 1 FROM mc_source WHERE doc=? AND project IS NOT NULL", pin) { true }
                    .isEmpty()
            ) {
                db.bindMemorySource(pin, db.newMemoryProject("QA"), listOf("QA"))
            }
            db.beginStudyCapture(doc, pin)
        }
    }

    override fun archive(db: Library, doc: String) {
        db.transaction { db.bindStudyArchive(doc, listOf("QA")) }
    }

    override fun grant(db: Library, doc: String, before: Long, turn: Long, revision: Long) {
        db.transaction {
            db.grantStudyTurn(doc, before, 2, Identity.OTHER)
            db.grantStudyTurn(doc, turn, revision, Identity.SELF)
        }
    }
}
