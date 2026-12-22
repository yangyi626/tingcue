// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.UUID
import org.json.JSONObject

/** Only typed operations on validated local records. There is no generic Python/IPC command. */
internal fun TingCue.hermesCall(name: String, args: JSONObject): Any {
    val lab = learningPort != null
    require(args.getInt("schemaVersion") == 1) { "UNSUPPORTED" }
    args.put("opId", UUID.fromString(args.getString("requestId")).toString())
    val expected = args.getLong("expectedRevision")
    check(!erasing) { "CLEANUP_PENDING" }
    val management =
        name in setOf("hermes.board", "hermes.withdraw", "hermes.reset", "hermes.feedback") ||
            (name == "hermes.review" &&
                args.optString("action") in setOf("ignore", "forget", "pause"))
    check(lab || (learningStored && management)) { "UNSUPPORTED" }
    val idle = styleWindow()
    val window = contextFence.version
    fun available() = idle() && contextFence.current(window) && !contextFence.blocked && !erasing
    val result: Any =
        when (name) {
            "hermes.board" -> return library.studyBoard()
            "hermes.options" -> {
                val o = synchronized(library) { library.learningOptions() }
                if (
                    (!o.keep && args.studyFlag("keep")) ||
                        (!o.reflect && args.studyFlag("reflect")) ||
                        (!o.use && args.studyFlag("use"))
                )
                    check(idle()) { "BUSY" }
                library.setLearningOptions(args)
                true
            }
            "hermes.search" -> {
                check(available()) { "BUSY" }
                return try {
                    nativeIndex.search(args.getString("id"), args.getString("query"), ::available)
                } finally {
                    main.post { resumeStyles() }
                }
            }
            "hermes.preview",
            "hermes.queue" -> {
                check(expected == args.getLong("revision")) { "STALE" }
                synchronized(library) {
                    check(available() && library.canStudy()) { "BUSY" }
                    check(library.learningOptions().keep) { "NO_CONSENT" }
                    if (name == "hermes.preview") return library.studyPreview(args, localReview = true)
                    check(args.studyFlag("allowContext")) { "NO_CONSENT" }
                    if (args.studyFlag("reflect")) {
                        check(keys.configured()) { "noKey" }
                        check(library.learningOptions().reflect) { "NO_CONSENT" }
                        check(
                            library
                                .rows(
                                    "SELECT 1 FROM review_budget WHERE day=? AND (tasks>=? OR requests>=?)",
                                    localDay(System.currentTimeMillis()),
                                    DAILY_TASKS.toString(),
                                    DAILY_CALLS.toString(),
                                ) {
                                    true
                                }
                                .isEmpty()
                        ) {
                            "BUDGET"
                        }
                    }
                    library.epochs.aroundCommit { library.queueStudy(args, localReview = true) }
                }
            }
            "hermes.review" -> {
                if (args.getString("action") !in setOf("pause", "forget", "ignore"))
                    check(idle()) { "BUSY" }
                library.reviewSkill(args)
                true
            }
            "hermes.mirror" -> {
                if (args.studyFlag("enabled")) check(idle()) { "BUSY" }
                library.selectMemory(args)
                true
            }
            "hermes.feedback" -> library.rateSkillCue(args)
            "hermes.withdraw" -> {
                library.epochs.aroundCommit { library.withdrawStudy(args, revokeTurns = true) }
                true
            }
            "hermes.rebuild" -> {
                check(available()) { "BUSY" }
                synchronized(library) {
                    check(expected == library.learningOptions().revision) { "STALE" }
                    library.exec("UPDATE hermes_sync SET attempts=0")
                }
                true
            }
            "hermes.reset" -> {
                synchronized(library) {
                    library.transaction {
                        library.styleOperation(args) {
                            check(
                                expected == library.learningOptions().revision &&
                                    args.studyFlag("confirmed")
                            ) {
                                "STALE"
                            }
                            library.exec("DELETE FROM experience WHERE realm<>''")
                            library.exec("DELETE FROM learning_job WHERE extractor=2")
                            library.eraseHermesSettings()
                        }
                    }
                }
                true
            }
            else -> error("UNSUPPORTED")
        }
    main.post {
        if (!contextFence.blocked) {
            documentRevision++
            resumeStyles()
            update()
        }
    }
    return result
}
