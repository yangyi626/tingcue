// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/** A single, already-confirmed operation. No transcript, avatar, path or secret is journaled. */
internal class EraseJournal(private val db: Library) {
    enum class Step {
        RECORDINGS,
        CONSENT,
        VOICE,
        SPEAKER_HISTORY,
        PROFILE,
        AVATAR,
        CREDENTIALS,
        APP_DATA,
    }

    private fun steps(scope: String): List<Step> =
        when (scope) {
            "recordings" -> listOf(Step.RECORDINGS)
            "voiceHistory" -> listOf(Step.VOICE, Step.SPEAKER_HISTORY)
            "profile" -> listOf(Step.CONSENT, Step.VOICE, Step.PROFILE, Step.AVATAR)
            "all" -> steps("profile") + listOf(Step.CREDENTIALS, Step.APP_DATA)
            else -> error("invalid")
        }

    data class Job(val scope: String, val epoch: Long, val step: Step)

    @Synchronized
    fun pending(): Job? =
        synchronized(db) {
            db.rows("SELECT scope,epoch,step FROM erase_job WHERE id=1") {
                    Job(it.getText(0), it.getLong(1), Step.valueOf(it.getText(2)))
                }
                .singleOrNull()
                ?.also { check(it.step in steps(it.scope)) }
        }

    @Synchronized
    fun begin(tickets: EraseTickets, scope: String, token: String, epoch: Long) =
        synchronized(db) {
            check(pending() == null) { "BUSY" }
            tickets.consume(scope, token)
            db.exec(
                "INSERT INTO erase_job VALUES(1,?,?,?)",
                scope,
                epoch.toString(),
                steps(scope).first().name,
            )
        }

    // Commit the next step only after success. A process death may repeat the last
    // deletion, so effects must be idempotent. Never take the database lock over Keystore.
    @Synchronized
    fun finish(effect: (Job) -> Unit) {
        val job = pending() ?: return
        val plan = steps(job.scope)
        for (i in plan.indexOf(job.step)..plan.lastIndex) {
            val step = plan[i]
            if (step == Step.PROFILE) {
                db.memory.erase()
                db.eraseUserProfile()
            }
            else if (step == Step.SPEAKER_HISTORY) db.eraseSpeakerHistory()
            else if (step == Step.RECORDINGS) db.eraseRecordings()
            else effect(job.copy(step = step))
            // Android kills the process asynchronously. Only the OS can confirm this
            // final step by removing the database, so leave the marker until then.
            if (step == Step.APP_DATA) return
            synchronized(db) {
                if (i == plan.lastIndex) db.exec("DELETE FROM erase_job WHERE id=1")
                else db.exec("UPDATE erase_job SET step=? WHERE id=1", plan[i + 1].name)
            }
        }
    }
}

internal fun TingCue.finishErase() {
    eraseJournal.finish { job ->
        when (job.step) {
            EraseJournal.Step.CONSENT -> {
                check(
                    settings
                        .edit()
                        .putBoolean("styleOptIn", false)
                        .putLong("styleConsent", maxOf(styleConsent, job.epoch))
                        .commit()
                )
                preparedVoice.clear()
            }
            EraseJournal.Step.VOICE -> owner.change("delete")
            EraseJournal.Step.AVATAR ->
                check(java.io.File(noBackupFilesDir, "avatars").deleteRecursively()) { "NO_SPACE" }
            EraseJournal.Step.CREDENTIALS -> {
                keys.erase()
                beanKey.erase()
                BeanHistory(settings).clear()
                beanMonitor.clear()
            }
            EraseJournal.Step.APP_DATA ->
                check(
                    getSystemService(android.app.ActivityManager::class.java)
                        .clearApplicationUserData()
                )
            else -> error("invalid")
        }
    }
}
