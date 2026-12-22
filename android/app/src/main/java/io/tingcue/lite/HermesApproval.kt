// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

internal data class SkillDraft(
    val id: String,
    val job: String,
    val method: MethodCard,
    val proofs: List<String>,
    val previous: MethodCard?,
)

/** Resolve every source at its current revision on display and again within the commit. */
internal fun Library.skillDraft(id: String): SkillDraft? {
    val o = learningOptions()
    if (!o.keep || !o.reflect) return null
    val row =
        rows(
                """SELECT scope,job,base_revision,content,digest FROM skill_draft
        WHERE id=? AND consent=? AND status='pending'""",
                id,
                o.epoch.toString(),
            ) {
                List(5) { i -> it.getText(i) }
            }
            .singleOrNull() ?: return null
    val (realm, job, revision, content, hash) = row
    val old = currentSkill(realm)
    if (
        revision.toLong() != (old?.revision ?: 0L) ||
            content.toByteArray().size > 4096 ||
            skillHash(content) != hash ||
            hasCounter(realm) ||
            (old != null && (!old.activeNow() || !validSkill(old) || skillOwner(old) != "agent"))
    )
        return null
    val proofs =
        rows("SELECT job FROM skill_proof WHERE draft=? ORDER BY job", id) { it.getText(0) }
    if (proofs.size != 2 || job !in proofs) return null
    val pair = validProof(job, realm) ?: return null
    val peer = proofs.single { it != job }
    val other = validProof(peer, realm) ?: return null
    // Two individually valid observations still have to be the exact pair the user previewed.
    val plan = StudyPlan(pair, peer, other, old)
    if (
        rows("SELECT seal FROM review_input WHERE job=? AND peer=?", job, plan.peer) {
                it.getText(0)
            }
            .singleOrNull() != plan.seal()
    )
        return null
    val sample = pair.sample
    if (
        pair.epoch != o.epoch ||
            other.epoch != o.epoch ||
            pair.root == other.root ||
            sample.doc == other.sample.doc ||
            sample.fingerprint() == other.sample.fingerprint()
    )
        return null
    val lang = sample.scope.lang
    val phrase = sample.check.parseSkill(lang, content) ?: return null
    if (phrase == old?.action) return null
    val zh = lang == "zh"
    val method =
        MethodCard(
            old?.id ?: id,
            revision.toLong(),
            sample.scope,
            sample.check,
            "pending",
            o.epoch,
            old?.expires ?: 0L,
            if (zh) "决定是否交付前先核实" else "Verify before committing to delivery",
            phrase,
            if (zh) "在两场独立评审中，你都主动追问了这一项。" else "You asked about this in two independent reviews.",
            deliveryBoundary(lang),
            realm,
        )
    return SkillDraft(id, job, method, proofs, old)
}

internal fun Library.skillReady(c: MethodCard) =
    c.activeNow() &&
        validSkill(c) &&
        !hasCounter(c.realm) &&
        rows(
                """SELECT 1 FROM hermes_projection p JOIN hermes_settings h
        ON p.profile=h.profile AND p.consent=h.epoch
        WHERE p.scope=? AND p.kind='skill' AND p.object_id=? AND p.revision=? AND p.digest=?
        AND NOT EXISTS (SELECT 1 FROM hermes_sync WHERE scope=p.scope)""",
                c.realm,
                c.id,
                c.revision.toString(),
                skillHash(c.skillText()),
            ) {
                true
            }
            .isNotEmpty()

private fun Library.acceptDraft(args: JSONObject, expected: Long, ignore: Boolean) {
    val d = skillDraft(args.getString("id")) ?: error("STALE")
    val c = d.method
    check(expected == c.revision) { "STALE" }
    if (ignore) {
        setReviewStage(d.job, "ignored")
        scheduleProjection(c.realm)
    } else {
        check(canStudy()) { "BUSY" }
        val method = args.optString("method", c.action)
        val expires = args.optLong("expires", c.expires)
        require(
            method in c.goal.phrasings(c.scope.lang) &&
                (expires == 0L || expires > System.currentTimeMillis())
        ) {
            "invalid"
        }
        saveSkill(
            c.copy(revision = expected + 1, status = "active", action = method, expires = expires),
            d.proofs,
            if (method == c.action) "agent" else "user",
        )
    }
    exec("DELETE FROM skill_draft WHERE id=?", d.id)
}

internal fun Library.forgetRealm(realm: String) {
    require(realm.isNotBlank())
    exec("DELETE FROM skill_draft WHERE scope=?", realm)
    exec("DELETE FROM experience WHERE realm=?", realm)
    exec(
        "DELETE FROM learning_job WHERE extractor=2 AND id IN (SELECT job FROM review_run WHERE scope=?)",
        realm,
    )
    scheduleProjection(realm, "erase")
}

internal fun Library.reviewSkill(args: JSONObject) =
    synchronized(this) {
        transaction {
            styleOperation(args) {
                val action = args.getString("action")
                val expected = args.getLong("expectedRevision")
                check(args.studyFlag("confirmed")) { "STALE" }
                if (action == "approve" || action == "ignore") {
                    acceptDraft(args, expected, action == "ignore")
                    return@styleOperation
                }
                val c =
                    cards("realm<>'' AND id=? AND current=1", args.getString("id")).singleOrNull()
                        ?: error("STALE")
                check(c.revision == expected) { "STALE" }
                if (action == "forget") {
                    forgetRealm(c.realm)
                    return@styleOperation
                }
                if (action != "pause")
                    check(canStudy() && c.status != "conflict" && !hasCounter(c.realm)) {
                        "CONFLICT"
                    }
                val base =
                    if (action == "restore") {
                        val prior = args.getLong("from")
                        check(prior < expected)
                        cards(
                                "id=? AND revision=? AND realm=? AND status='active'",
                                c.id,
                                prior.toString(),
                                c.realm,
                            )
                            .singleOrNull() ?: error("STALE")
                    } else c
                check(validSkill(base)) { "STALE" }
                val edited =
                    when (action) {
                        "pause" -> {
                            check(c.status == "active") { "STALE" }
                            c.copy(status = "paused")
                        }
                        "resume" -> {
                            check(c.status == "paused") { "STALE" }
                            c.copy(status = "active")
                        }
                        "edit" -> {
                            val method = args.getString("method")
                            require(method in c.goal.phrasings(c.scope.lang)) { "invalid" }
                            check(c.status == "active" || c.status == "paused") { "STALE" }
                            c.copy(action = method, expires = args.optLong("expires", c.expires))
                        }
                        "restore" -> base
                        else -> error("invalid")
                    }
                check(
                    action == "pause" ||
                        edited.expires == 0L ||
                        edited.expires > System.currentTimeMillis()
                ) {
                    "STALE"
                }
                exec("DELETE FROM skill_draft WHERE scope=?", c.realm)
                saveSkill(
                    edited.copy(revision = expected + 1),
                    cardJobs(base),
                    if (action == "edit" && c.action != edited.action) "user" else skillOwner(base),
                )
            }
        }
    }
