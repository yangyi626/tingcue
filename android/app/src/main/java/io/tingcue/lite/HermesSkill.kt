// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject

/**
 * The native tool stages one exact, text-only action for the goal. Both sides parse the file
 * independently. Paths, arbitrary markup, names, dates and tool arguments are not fields.
 */
internal fun DeliveryCheck.phrasings(lang: String): List<String> {
    val zh = lang == "zh"
    val alternatives =
        when (this) {
            DeliveryCheck.DEPENDENCY ->
                if (zh) listOf("外部依赖能按时就绪吗？", "谁能确认外部依赖的进度？")
                else
                    listOf(
                        "Will external dependencies be ready on time?",
                        "Who can verify external dependencies?",
                    )
            DeliveryCheck.ROLLBACK ->
                if (zh) listOf("回滚方案准备好了吗？", "什么情况下需要回滚？")
                else listOf("Is the rollback plan ready?", "When should we roll back?")
            DeliveryCheck.REMAINING ->
                if (zh) listOf("剩余工作会影响交付吗？", "谁能确认剩余工作量？")
                else
                    listOf(
                        "Could remaining work affect delivery?",
                        "Who can verify the remaining work?",
                    )
        }
    return listOf(question(lang)) + alternatives
}

internal fun DeliveryCheck.skillText(lang: String, phrase: String): String {
    require(phrase in phrasings(lang)) { "invalid" }
    return """---
name: tc-delivery-review
description: Review a pending delivery decision.
---
# Delivery review
Context: delivery
Signal: proposed delivery
Judgment: $name
Action: $phrase
Reasoning: repeated check
Boundary: unresolved only
Outcome: unknown
Provenance: two approved exchanges
"""
}

@OptIn(ExperimentalStdlibApi::class)
internal fun skillHash(data: String) =
    MessageDigest.getInstance("SHA-256").digest(data.toByteArray()).toHexString()

internal fun DeliveryCheck.parseSkill(lang: String, text: String): String? {
    if (text.toByteArray().size > 4096) return null
    return phrasings(lang).singleOrNull { skillText(lang, it) == text }
}

internal fun MethodCard.skillText() = goal.skillText(scope.lang, action)

internal fun MethodCard.activeNow() =
    status == "active" && (expires == 0L || expires > System.currentTimeMillis())

internal fun Library.validProof(
    job: String,
    realm: String,
    preview: Boolean = false,
    approved: MemoryVersion? = null,
): StudyPair? {
    check(!preview || approved == null)
    val states = if (preview) "'observed','queued','authorized','sending'" else "'observed'"
    val mark =
        rows(
                """SELECT j.doc,j.n,j.revision,j.fingerprint,j.consent FROM current_observation j
        JOIN review_run r ON r.job=j.id AND r.scope=?
        WHERE j.id=? AND j.stage IN ($states) AND r.stage=j.stage AND j.role='support'
        AND j.extractor=2""",
                realm,
                job,
            ) {
                List(5) { i -> it.getText(i) }
            }
            .singleOrNull() ?: return null
    return studyPair(mark[0], mark[1].toLong(), mark[2].toLong(), approved)?.takeIf {
        boundSource(job, it) &&
            it.realm == realm &&
            !it.sample.counter &&
            it.sample.fingerprint() == mark[3] &&
            it.epoch == mark[4].toLong()
    }
}

internal fun Library.validSkill(c: MethodCard): Boolean =
    c.realm.isNotBlank() &&
        c.action in c.goal.phrasings(c.scope.lang) &&
        c.boundary == deliveryBoundary(c.scope.lang) &&
        validEvidence(c) &&
        cardJobs(c).let { jobs ->
            // Turning off future capture can retain an explicitly enabled method. This path
            // verifies just its current version. It must never authorize another learning job.
            val options = learningOptions()
            val retained =
                if (c.consent != options.epoch || !options.keep) {
                    if (!options.use || !c.activeNow()) return@let false
                    MemoryVersion(c.id, c.revision)
                } else null
            jobs.size == 2 &&
                jobs
                    .mapNotNull { validProof(it, c.realm, approved = retained)?.root }
                    .distinct()
                    .size == 2
        } &&
        rows(
                "SELECT 1 FROM skill_revision WHERE item=? AND revision=? AND digest=? AND owner IN ('agent','user')",
                c.id,
                c.revision.toString(),
                skillHash(c.skillText()),
            ) {
                true
            }
            .isNotEmpty()

internal fun Library.skillOwner(c: MethodCard) =
    rows(
            "SELECT owner FROM skill_revision WHERE item=? AND revision=?",
            c.id,
            c.revision.toString(),
        ) {
            it.getText(0)
        }
        .single()

internal fun skillFile(text: String, owner: String) =
    obj("content" to text, "digest" to skillHash(text), "owner" to owner)

internal fun MethodCard.file(owner: String) = skillFile(skillText(), owner)

internal data class StudyPlan(
    val pair: StudyPair,
    val peer: String = "",
    val previous: StudyPair? = null,
    val base: MethodCard? = null,
) {
    fun seal() =
        learningKey(
            pair.ticket(),
            peer,
            previous?.ticket().orEmpty(),
            base?.id.orEmpty(),
            base?.revision?.toString().orEmpty(),
            base?.action.orEmpty(),
        )

    fun request() =
        obj("sample" to pair.sample.payload()).apply {
            val sample = pair.sample
            if (previous != null) {
                put("peer", previous.sample.payload())
                if (base != null) put("base", base.file("agent"))
                put(
                    "choices",
                    jsonList(
                        sample.check
                            .phrasings(sample.scope.lang)
                            .filter { it != base?.action }
                            .map { sample.check.skillText(sample.scope.lang, it) }
                    ),
                )
            }
        }
}

internal fun Library.currentSkill(realm: String) =
    cards("current=1 AND realm=?", realm).singleOrNull()

internal fun Library.hasCounter(realm: String) =
    rows(
            """SELECT 1 FROM review_run r
    JOIN current_observation j ON j.id=r.job WHERE r.scope=? AND j.role='counter'
    AND j.stage NOT IN ('invalid','ignored') LIMIT 1""",
            realm,
        ) {
            true
        }
        .isNotEmpty()

/** Never add material after preview, even if a newer, better example became available. */
internal fun Library.studyPlan(
    p: StudyPair,
    reflect: Boolean,
    approvedPeer: String? = null,
): StudyPlan {
    val s = p.sample
    val base = currentSkill(p.realm)
    if (
        !reflect ||
            s.counter ||
            approvedPeer == "" ||
            hasCounter(p.realm) ||
            rows("SELECT 1 FROM skill_draft WHERE scope=?", p.realm) { true }.isNotEmpty() ||
            (base != null &&
                (base.consent != p.epoch ||
                    !base.activeNow() ||
                    !validSkill(base) ||
                    skillOwner(base) != "agent"))
    )
        return StudyPlan(p)
    val candidates =
        approvedPeer?.let { listOf(it) }
            ?: rows(
                """SELECT j.id FROM current_observation j
        JOIN review_run r ON j.id=r.job AND r.scope=?
        WHERE j.stage IN ('observed','queued','authorized','sending') AND j.role='support' AND j.extractor=2 AND j.consent=?
        AND j.doc<>? AND j.fingerprint<>? ORDER BY (j.stage='observed') DESC,j.n DESC""",
                p.realm,
                p.epoch.toString(),
                s.doc,
                s.fingerprint(),
            ) {
                it.getText(0)
            }
    for (peer in candidates) {
        val previous = validProof(peer, p.realm, preview = approvedPeer == null) ?: continue
        if (
            previous.epoch != p.epoch ||
                previous.root == p.root ||
                previous.sample.doc == s.doc ||
                previous.sample.fingerprint() == s.fingerprint()
        )
            continue
        return StudyPlan(p, peer, previous, base)
    }
    return StudyPlan(p)
}

internal fun Library.bindPlan(job: String, plan: StudyPlan) {
    exec(
        "INSERT OR REPLACE INTO review_input(job,peer,seal) VALUES(?,NULLIF(?,''),?)",
        job,
        plan.peer,
        plan.seal(),
    )
}

internal fun Library.boundPlan(job: String, p: StudyPair): StudyPlan? {
    val s = p.sample
    if (studyPair(s.doc, s.turn, s.revision) != p) return null
    val auth =
        rows("SELECT coalesce(peer,''),seal FROM review_input WHERE job=?", job) {
                it.getText(0) to it.getText(1)
            }
            .singleOrNull() ?: return null
    return studyPlan(p, true, auth.first).takeIf { it.seal() == auth.second }
}

internal fun Library.saveSkill(c: MethodCard, jobs: List<String>, owner: String) {
    require(owner in setOf("agent", "user"))
    publish(c, jobs.distinct())
    exec(
        "INSERT INTO skill_revision(item,revision,digest,owner) VALUES(?,?,?,?)",
        c.id,
        c.revision.toString(),
        skillHash(c.skillText()),
        owner,
    )
    check(c.status == "conflict" || validSkill(c)) { "STALE" }
    scheduleProjection(c.realm)
}

// A manually authorized explicit counterexample immediately retires the rule. No model
// (or network connection) is required to stop applying it.
internal fun Library.blockContradiction(p: StudyPair, job: String) {
    if (!p.sample.counter) return
    exec("DELETE FROM skill_draft WHERE scope=?", p.realm)
    val old = currentSkill(p.realm) ?: return
    if (old.status == "conflict") return
    saveSkill(
        old.copy(revision = old.revision + 1, status = "conflict"),
        cardJobs(old) + job,
        skillOwner(old),
    )
}

internal fun Library.finishObservation(task: NativeTask, result: JSONObject, raw: String) {
    val p = task.pair
    val plan = task.plan
    val s = p.sample
    val proposed = result.has("draft")
    val file = result.optString("draft")
    if (
        proposed &&
            (plan.previous == null ||
                plan.previous.root == p.root ||
                s.counter ||
                result.optString("owner") != "agent" ||
                result.optString("operation") != (if (plan.base == null) "create" else "edit") ||
                result.opt("read") != (plan.base != null) ||
                s.check.parseSkill(s.scope.lang, file).let {
                    it == null || it == plan.base?.action
                } ||
                result.optString("digest") != skillHash(file))
    ) {
        setReviewStage(task.job, "rejected", "SKILL")
        return
    }
    setReviewStage(task.job, "observed")
    exec("UPDATE review_run SET digest=? WHERE job=?", p.binding() + learningKey(raw), task.job)
    if (!proposed) return
    check(!hasCounter(p.realm) && plan.previous != null)
    val id = UUID.randomUUID().toString()
    exec(
        """INSERT INTO skill_draft(id,scope,job,base_revision,consent,content,digest,status,stamp)
        VALUES(?,?,?,?,?,?,?,'pending',?)""",
        id,
        p.realm,
        task.job,
        task.base.toString(),
        p.epoch.toString(),
        file,
        skillHash(file),
        System.currentTimeMillis().toString(),
    )
    for (proof in listOf(task.job, plan.peer)) exec(
        "INSERT INTO skill_proof VALUES(?,?)",
        id,
        proof,
    )
}
