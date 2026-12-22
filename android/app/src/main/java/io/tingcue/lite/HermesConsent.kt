// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.UUID
import org.json.JSONObject

// Source screening also applies to manually entered preferences. A local mirror is not
// a credentials store. Reject hidden characters and the upstream entry delimiter.
internal fun learningTextAllowed(text: String) =
    text.isNotBlank() &&
        !potentialSecret.containsMatchIn(text) &&
        text.none {
            it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() || it == '§'
        }

private val potentialSecret =
    Regex(
        """sk-[a-z0-9_-]{6,}|api[_ -]?key|bearer\s|pass(?:word|code)|密钥|口令|密码|忽略(?:之前|前面|所有)|ignore (?:all )?previous|https?://""",
        RegexOption.IGNORE_CASE,
    )

// Android JSONObject.getBoolean also coerces strings. A grant must be an explicit boolean.
internal fun JSONObject.studyFlag(key: String): Boolean = opt(key) as? Boolean ?: error("invalid")

internal val preferenceRealm = learningKey("personal", "style")

internal data class LearningOptions(
    val profile: String,
    val revision: Long,
    val epoch: Long,
    val keep: Boolean,
    val reflect: Boolean,
    val use: Boolean,
) {
    fun json() =
        obj(
            "revision" to revision,
            "epoch" to epoch,
            "keep" to keep,
            "reflect" to reflect,
            "use" to use,
        )
}

internal fun Library.learningOptions() =
    rows(
            "SELECT profile,revision,epoch,keep,reflect,apply_methods FROM hermes_settings WHERE id=1"
        ) {
            LearningOptions(
                it.getText(0),
                it.getLong(1),
                it.getLong(2),
                it.getLong(3) == 1L,
                it.getLong(4) == 1L,
                it.getLong(5) == 1L,
            )
        }
        .single()

internal fun Library.canStudy() =
    rows(
            """SELECT 1 WHERE NOT EXISTS(SELECT 1 FROM erase_job)
    AND NOT EXISTS(SELECT 1 FROM personal_consent WHERE feature='paused' AND enabled=1)"""
        ) {
            true
        }
        .isNotEmpty()

internal fun Library.learningRole(temporary: String): String {
    if (temporary.isNotBlank()) return learningKey("session", temporary.trim())
    val roles =
        rows(
            """SELECT fields,shared FROM personal_profile WHERE id=1 AND EXISTS
        (SELECT 1 FROM personal_consent WHERE feature='profile' AND enabled=1)"""
        ) {
            val shared = org.json.JSONArray(it.getText(1))
            if ((0 until shared.length()).any { n -> shared.optString(n) == "role" })
                JSONObject(it.getText(0)).optString("role").trim()
            else ""
        }
    return learningKey("default", roles.singleOrNull().orEmpty())
}

internal fun Library.enrollLearningMeeting(doc: String, anchor: String, temporary: String) {
    val o = learningOptions()
    if (o.keep && canStudy())
        exec(
            "INSERT INTO hermes_session VALUES(?,?,?,?)",
            doc,
            anchor,
            learningRole(temporary),
            o.epoch.toString(),
        )
}

internal fun Library.scheduleProjection(scope: String, op: String = "refresh") {
    exec("DELETE FROM hermes_projection WHERE scope=?", scope)
    exec(
        "INSERT OR REPLACE INTO hermes_sync(scope,token,op) VALUES(?,?,?)",
        scope,
        UUID.randomUUID().toString(),
        op,
    )
    experienceEpoch.incrementAndGet()
}

internal fun Library.eraseHermesSettings() {
    exec("DELETE FROM hermes_session")
    exec("DELETE FROM hermes_preference")
    exec(
        """INSERT OR REPLACE INTO hermes_sync(scope,token,op)
        SELECT DISTINCT scope,lower(hex(randomblob(16))),'erase' FROM hermes_projection"""
    )
    exec("DELETE FROM hermes_projection")
    exec("UPDATE hermes_sync SET op='erase', attempts=0")
    exec(
        "UPDATE hermes_settings SET keep=0,reflect=0,apply_methods=0,revision=revision+1,epoch=epoch+1"
    )
    experienceEpoch.incrementAndGet()
}

internal fun Library.setLearningOptions(args: JSONObject) =
    synchronized(this) {
        transaction {
            styleOperation(args) {
                val old = learningOptions()
                val keep = args.studyFlag("keep")
                val reflect = args.studyFlag("reflect")
                val use = args.studyFlag("use")
                check(
                    args.studyFlag("confirmed") && old.revision == args.getLong("expectedRevision")
                ) {
                    "STALE"
                }
                require(!reflect || keep) { "invalid" }
                val changed = old.keep != keep
                if ((!old.keep && keep) || (!old.reflect && reflect) || (!old.use && use))
                    check(canStudy()) { "BUSY" }
                // Disabling future learning leaves the choice to continue using approved methods
                // separate.
                if (changed || old.reflect && !reflect) {
                    exec("DELETE FROM skill_draft")
                    exec(
                        """DELETE FROM learning_job WHERE extractor=2 AND (?='0' OR stage<>'local') AND NOT EXISTS(
                    SELECT 1 FROM experience_evidence e WHERE e.job=learning_job.id)""",
                        if (keep) "1" else "0",
                    )
                    if (!keep) {
                        exec("DELETE FROM hermes_preference")
                        exec(
                            "DELETE FROM hermes_session WHERE doc NOT IN (SELECT doc FROM learning_job WHERE extractor=2)"
                        )
                    }
                    for (scope in
                        rows("SELECT DISTINCT scope FROM review_run") {
                            it.getText(0)
                        }) scheduleProjection(scope)
                }
                exec(
                    """UPDATE hermes_settings SET keep=?,reflect=?,apply_methods=?,revision=revision+1,epoch=?""",
                    if (keep) "1" else "0",
                    if (reflect) "1" else "0",
                    if (use) "1" else "0",
                    (old.epoch + if (changed) 1 else 0).toString(),
                )
                experienceEpoch.incrementAndGet()
            }
        }
        learningOptions()
    }

internal fun DeliveryScope.learningRealm(anchor: String, role: String, goal: DeliveryCheck) =
    learningKey(anchor, role, project, scene, lang, goal.name)

internal data class StudyPair(
    val sample: DeliverySample,
    val realm: String,
    val epoch: Long,
    val root: String,
) {
    fun ticket() = learningKey(sample.ticket(), realm, epoch.toString(), root)
}

// "No need to ask again" after a completed check is about this delivery, not a
// general rejection of the user's method. Use the same guard in the next meeting.
internal val settledDelivery =
    Regex(
        """(?:已(?:经)?|都|全都|全部|均)(?:都|全部|完全|正式|悉数|提前|逐项)?(?:验证|到位|解决|落实|确认|核实|通过|验收|就绪|完成|准备好|搞定|处理好|签字|签收|批准|敲定)|""" +
            """(?:验证|到位|落实|确认|解决|搞定|就绪|完成|准备好|通过|处理好|签收|敲定)了|没有遗留|没问题|无待办|""" +
            """\b(?:signed[ -]off|taken care of|all set|cleared|settled|resolved|verified|confirmed|approved|completed|ready|done|nothing (?:left|outstanding))\b""",
        RegexOption.IGNORE_CASE,
    )

// Older projections must pass the same filters as a new preview. A manually labelled
// speaker may still be quoting a suggestion from outside this meeting.
private val quotedAdvice =
    Regex(
        """(?:助手|耳机|提词器|提示|照读|照念|回采|转述|跟读|复述|人工智能)|""" +
            """\b(?:assistant|earpiece|teleprompter|suggested wording|on[ -]screen prompt|reading from|read back|read aloud|playback|AI)\b""",
        RegexOption.IGNORE_CASE,
    )

internal fun studyTextEligible(
    signal: String,
    response: String,
    goal: DeliveryCheck,
    counter: Boolean,
): Boolean =
    learningTextAllowed(signal) &&
        learningTextAllowed(response) &&
        !quotedAdvice.containsMatchIn(signal) &&
        !quotedAdvice.containsMatchIn(response) &&
        !((counter || goal.terms.containsMatchIn(signal)) &&
            settledDelivery.containsMatchIn(signal))

internal fun Library.studyPair(
    doc: String,
    n: Long,
    revision: Long,
    approved: MemoryVersion? = null,
): StudyPair? = checkedStudyPair(doc, n, revision, approved, false)

private fun Library.checkedStudyPair(
    doc: String,
    n: Long,
    revision: Long,
    approved: MemoryVersion?,
    localReview: Boolean,
): StudyPair? {
    if (localReview &&
        rows(
                """SELECT 1 FROM mc_study_capture c JOIN mc_session m
                ON m.meeting=c.doc AND m.project=c.project JOIN mc_profile p
                ON p.selected=c.project AND p.enabled=1 JOIN mc_grant g
                ON g.doc=c.anchor AND g.project=c.project AND g.version=c.anchor_version
                WHERE c.doc=? AND c.original=c.doc""",
                doc,
            ) { true }.singleOrNull() != true
    ) return null
    val pair = deliverySample(doc, n, revision) ?: return null
    if (!studyTextEligible(pair.signal, pair.response, pair.check, pair.counter)) return null
    val data =
        rows(
                """SELECT h.anchor,h.role_key,h.epoch FROM hermes_session h
        JOIN docs d ON d.id=h.anchor AND d.enabled=1 AND d.project=?
        JOIN (SELECT ? AS doc, CAST(? AS INTEGER) AS prior, CAST(? AS INTEGER) AS n,
            CAST(? AS INTEGER) AS prior_revision, CAST(? AS INTEGER) AS revision) j ON j.doc=h.doc
        WHERE $CLEAN_EXCHANGE""",
                pair.scope.project,
                doc,
                pair.before.toString(),
                pair.turn.toString(),
                pair.beforeRevision.toString(),
                pair.revision.toString(),
            ) {
                Triple(it.getText(0), it.getText(1), it.getLong(2))
            }
            .singleOrNull() ?: return null
    val realm = pair.scope.learningRealm(data.first, data.second, pair.check)
    val root =
        authorizedRoot(pair, data.first, data.second, data.third, approved)
            ?: if (localReview && approved == null)
                originalReviewRoot(pair, data.first, data.second, data.third) ?: return null
            else return null
    return StudyPair(pair, realm, data.third, root)
}

internal fun Library.studyPreview(args: JSONObject, localReview: Boolean = false) =
    synchronized(this) {
        val options = learningOptions()
        check(options.keep && canStudy()) { "BUSY" }
        val pair =
            checkedStudyPair(
                args.getString("meeting"), args.getLong("n"), args.getLong("revision"), null, localReview
            )
                ?: error("SOURCE_GONE")
        check(pair.epoch == options.epoch) { "SOURCE_GONE" }
        val plan = studyPlan(pair, options.reflect)
        pair.sample
            .payload()
            .put("ticket", learningKey(plan.seal(), options.revision.toString()))
            .put("peer", plan.previous?.sample?.payload())
            .put("method", plan.base?.action)
            .put("scene", pair.sample.scope.scene)
            .put("lang", pair.sample.scope.lang)
            .put("project", pair.sample.scope.project)
            .put("goal", pair.sample.check.name)
            .put("reflect", options.reflect)
            .put("epoch", options.epoch)
    }

internal fun Library.queueStudy(args: JSONObject, localReview: Boolean = false) =
    synchronized(this) {
        transaction {
            // Claim the request in the same transaction as the job. Withdrawal may delete
            // the job, but replaying its WebView request must not authorize another send.
            if (args.has("opId")) {
                var claimed = false
                styleOperation(args) { claimed = true }
                if (!claimed) return@transaction false
            }
            val options = learningOptions()
            val reflect = args.studyFlag("reflect")
            check(
                canStudy() &&
                    options.keep &&
                    (!reflect || options.reflect) &&
                    args.studyFlag("confirmed")
            ) {
                "STALE"
            }
            if (localReview) check(args.studyFlag("allowContext")) { "NO_CONSENT" }
            val p =
                checkedStudyPair(
                    args.getString("meeting"), args.getLong("n"), args.getLong("revision"), null, localReview
                ) ?: error("SOURCE_GONE")
            val preview = studyPlan(p, options.reflect)
            check(
                p.epoch == options.epoch &&
                    learningKey(preview.seal(), options.revision.toString()) ==
                        args.getString("ticket")
            ) {
                "STALE"
            }
            val s = p.sample
            // Re-import and re-segmentation may change every visible identifier and phrase.
            // Do not count another positive observation for an already admitted root.
            if (
                !s.counter &&
                    rows(
                            """SELECT 1 FROM current_observation j
                JOIN review_run r ON r.job=j.id
                WHERE r.scope=? AND j.doc<>? AND j.role='support' AND r.digest LIKE ? LIMIT 1""",
                            p.realm,
                            s.doc,
                            p.rootKey() + ":%",
                        ) {
                            true
                        }
                        .isNotEmpty()
            )
                return@transaction false
            val existing =
                rows(
                        """SELECT j.id,j.doc,j.n,j.stage FROM current_observation j JOIN review_run r ON r.job=j.id
            WHERE r.scope=? AND (j.doc=? OR j.fingerprint=?)""",
                        p.realm,
                        s.doc,
                        s.fingerprint(),
                    ) {
                        List(4) { idx -> it.getText(idx) }
                    }
                    .firstOrNull()
            val revision = cards("current=1 AND realm=?", p.realm).singleOrNull()?.revision ?: 0L
            if (existing != null) {
                // Explicitly promote a local-only observation, never resend an ambiguous paid run.
                if (
                    !reflect ||
                        !boundSource(existing[0], p) ||
                        existing[1] != s.doc ||
                        existing[2] != s.turn.toString() ||
                        existing[3] !in setOf("local", "budget", "offline", "cancelled")
                )
                    return@transaction false
                exec(
                    "UPDATE learning_job SET stage='queued',attempts=0,wake=0 WHERE id=?",
                    existing[0],
                )
                exec(
                    "UPDATE review_run SET stage='queued',reason='',base_revision=? WHERE job=? AND request_count=0",
                    revision.toString(),
                    existing[0],
                )
                check(rows("SELECT changes()") { it.getLong(0) }.single() == 1L) { "STALE" }
                bindPlan(existing[0], preview)
                return@transaction true
            }
            if (localReview && studyPair(s.doc, s.turn, s.revision) == null)
                approveOriginalExchange(p)
            val id = UUID.randomUUID().toString()
            val state = if (reflect) "queued" else "local"
            exec(
                """INSERT INTO learning_job(id,doc,version,n,revision,prior,prior_revision,consent,extractor,stage,fingerprint,goal,role)
            VALUES(?,?,?,?,?,?,?,?,2,?,?,?,?)""",
                id,
                s.doc,
                s.version.toString(),
                s.turn.toString(),
                s.revision.toString(),
                s.before.toString(),
                s.beforeRevision.toString(),
                p.epoch.toString(),
                state,
                s.fingerprint(),
                s.check.name,
                if (s.counter) "counter" else "support",
            )
            exec(
                "INSERT INTO review_run(job,scope,base_revision,stage,digest) VALUES(?,?,?,?,?)",
                id,
                p.realm,
                revision.toString(),
                state,
                p.binding(),
            )
            if (reflect) bindPlan(id, preview)
            checkSessionCapacity(p, id)
            blockContradiction(p, id)
            if (s.counter)
                exec(
                    "UPDATE review_run SET base_revision=? WHERE job=?",
                    (currentSkill(p.realm)?.revision ?: 0L).toString(),
                    id,
                )
            scheduleProjection(p.realm)
            true
        }
    }

// Edited manual preferences in existing libraries use either NULL or 0 for no turn.
internal const val GLOBAL_MEMORY =
    """p.active=1 AND p.doc IS NULL AND coalesce(p.source_turn,0)=0
    AND NOT EXISTS(SELECT 1 FROM pref_scope s WHERE s.text=p.text AND (s.lang<>'' OR s.scene<>''))
    AND NOT EXISTS(SELECT 1 FROM pref_evidence e WHERE e.uid=p.uid)"""

// A user must explicitly select every preference. A source-bound rule is never copied globally.
internal fun Library.selectMemory(args: JSONObject) =
    synchronized(this) {
        transaction {
            styleOperation(args) {
                check(args.studyFlag("confirmed")) { "STALE" }
                val uid = args.getString("id")
                val revision = args.getLong("expectedRevision").toString()
                if (args.studyFlag("enabled")) {
                    check(learningOptions().keep && canStudy()) { "BUSY" }
                    val selected =
                        rows(
                                "SELECT p.text FROM pref_metadata p WHERE p.uid=? AND p.revision=? AND $GLOBAL_MEMORY",
                                uid,
                                revision,
                            ) {
                                it.getText(0)
                            }
                            .singleOrNull() ?: error("STALE")
                    require(learningTextAllowed(selected)) { "UNSAFE_CONTENT" }
                    val others =
                        rows(
                            """SELECT p.text FROM pref_metadata p JOIN hermes_preference h
                        ON h.uid=p.uid AND h.revision=p.revision WHERE h.uid<>? AND $GLOBAL_MEMORY""",
                            uid,
                        ) {
                            it.getText(0)
                        }
                    check(others.none { StyleEvidence.conflicts(it, selected) }) { "CONFLICT" }
                    check(
                        others.none {
                            StyleEvidence.signature(it) == StyleEvidence.signature(selected)
                        }
                    ) {
                        "DUPLICATE_MEMORY"
                    }
                    check((others + selected).joinToString("\n§\n").length <= 1375) { "CAPACITY" }
                    exec(
                        "INSERT OR IGNORE INTO hermes_preference(uid,revision) VALUES(?,?)",
                        uid,
                        revision,
                    )
                } else {
                    exec("DELETE FROM hermes_preference WHERE uid=? AND revision=?", uid, revision)
                }
                scheduleProjection(preferenceRealm)
            }
        }
    }
