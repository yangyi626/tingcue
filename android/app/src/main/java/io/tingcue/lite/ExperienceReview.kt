// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.util.UUID
import org.json.JSONObject

internal fun deliveryBoundary(lang: String) =
    if (lang == "zh") "已确认、承诺撤回或不影响交付时不问。"
    else "Skip if settled, withdrawn or unrelated to delivery."

internal data class MethodCard(
    val id: String,
    val revision: Long,
    val scope: DeliveryScope,
    val goal: DeliveryCheck,
    val status: String,
    val consent: Long,
    val expires: Long,
    val judgment: String,
    val action: String,
    val reasoning: String,
    val boundary: String,
    val realm: String = "",
)

internal fun Library.cards(where: String, vararg args: String) =
    rows(
        """SELECT id,revision,project,scene,lang,goal,status,consent,expires,judgment,action,reasoning,boundary,realm
        FROM experience WHERE $where ORDER BY stamp DESC,revision DESC""",
        *args,
    ) {
        MethodCard(
            it.getText(0),
            it.getLong(1),
            DeliveryScope(it.getText(2), it.getText(3), it.getText(4)),
            DeliveryCheck.valueOf(it.getText(5)),
            it.getText(6),
            it.getLong(7),
            it.getLong(8),
            it.getText(9),
            it.getText(10),
            it.getText(11),
            it.getText(12),
            it.getText(13),
        )
    }

internal fun Library.publish(card: MethodCard, jobs: List<String>) {
    experienceEpoch.incrementAndGet()
    exec("UPDATE experience SET current=0 WHERE id=? AND current=1", card.id)
    exec(
        """INSERT INTO experience VALUES(?,?,1,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
        card.id,
        card.revision.toString(),
        card.scope.project,
        card.scope.scene,
        card.scope.lang,
        card.goal.name,
        card.status,
        card.consent.toString(),
        card.expires.toString(),
        card.judgment,
        card.action,
        card.reasoning,
        card.boundary,
        System.currentTimeMillis().toString(),
        card.realm,
    )
    for (job in jobs) exec(
        "INSERT INTO experience_evidence VALUES(?,?,?)",
        card.id,
        card.revision.toString(),
        job,
    )
}

internal fun Library.combineDelivery(s: DeliverySample, consent: Long) {
    val (project, scene, lang) = s.scope
    val args = arrayOf(project, scene, lang, s.check.name)
    val scope = "project=? AND scene=? AND lang=? AND goal=?"
    val old = cards("current=1 AND realm='' AND $scope", *args).singleOrNull()
    if (old?.status == "invalid") return
    val observations =
        rows(
            """SELECT id,role FROM current_observation WHERE $scope AND extractor=1 AND stage='observed'
        AND (consent=? OR id IN (SELECT job FROM experience_evidence WHERE item=? AND revision=?))
        ORDER BY n""",
            *args,
            consent.toString(),
            old?.id.orEmpty(),
            old?.revision.toString(),
        ) {
            it.getText(0) to it.getText(1)
        }
    if (observations.count { it.second == "support" } < 2) return
    val conflict = observations.any { it.second == "counter" }
    if (old != null && old.status != "pending" && !s.counter) return
    val zh = lang == "zh"
    val next =
        old
            ?: MethodCard(
                UUID.randomUUID().toString(),
                0,
                s.scope,
                s.check,
                "pending",
                consent,
                0,
                if (zh) "交付前需要核实这一项" else "Check this before committing to delivery",
                s.check.question(lang),
                if (zh) "至少两场交付评审中，我在听到交付计划后追问了这一项。"
                else "I asked about this after a delivery plan in at least two reviews.",
                deliveryBoundary(lang),
            )
    publish(
        next.copy(revision = next.revision + 1, status = if (conflict) "conflict" else "pending"),
        observations.map { it.first },
    )
}

internal fun Library.cardJobs(c: MethodCard) =
    rows(
        """SELECT j.id FROM experience_evidence e
    JOIN current_observation j ON j.id=e.job AND j.stage='observed'
    WHERE e.item=? AND e.revision=? AND j.project=? AND j.scene=? AND j.lang=? AND j.goal=?""",
        c.id,
        c.revision.toString(),
        c.scope.project,
        c.scope.scene,
        c.scope.lang,
        c.goal.name,
    ) {
        it.getText(0)
    }

internal fun Library.validEvidence(c: MethodCard): Boolean {
    val checks =
        rows(
                """SELECT count(*),count(DISTINCT j.doc),count(DISTINCT j.fingerprint),
        sum(j.role='counter'),count(DISTINCT j.n) FROM experience_evidence e
        LEFT JOIN current_observation j ON j.id=e.job AND j.role IN ('support','counter') AND j.stage='observed'
        WHERE e.item=? AND e.revision=?""",
                c.id,
                c.revision.toString(),
            ) { r ->
                List(5) { r.getLong(it) }
            }
            .single()
    return checks[0] >= 2 &&
        checks[3] == 0L &&
        checks[0] == checks[1] &&
        checks[0] == checks[2] &&
        checks[0] == checks[4] &&
        checks[0] == cardJobs(c).size.toLong()
}

internal fun Library.reviewDelivery(args: JSONObject, consent: Long) =
    synchronized(this) {
        transaction {
            styleOperation(args) {
                val card =
                    cards("current=1 AND realm='' AND id=?", args.getString("id")).singleOrNull()
                        ?: error("STALE")
                check(card.revision == args.getLong("expectedRevision")) { "STALE" }
                val action = args.getString("action")
                if (action == "ignore" || action == "forget") {
                    check(
                        if (action == "ignore") card.status == "pending"
                        else args.getBoolean("confirmed")
                    ) {
                        "STALE"
                    }
                    experienceEpoch.incrementAndGet()
                    // Keep only a consumed job for a dismissal. Forget removes references and
                    // hashes.
                    if (action == "ignore")
                        exec(
                            """UPDATE learning_job SET stage='ignored' WHERE id IN
                    (SELECT job FROM experience_evidence WHERE item=?)""",
                            card.id,
                        )
                    else {
                        val jobs =
                            rows(
                                """SELECT job FROM experience_evidence WHERE item=?
                                UNION SELECT id FROM current_observation WHERE extractor=1 AND project=? AND scene=? AND lang=? AND goal=?""",
                                card.id,
                                card.scope.project,
                                card.scope.scene,
                                card.scope.lang,
                                card.goal.name,
                            ) {
                                it.getText(0)
                            }
                        for (job in jobs) exec("DELETE FROM learning_job WHERE id=?", job)
                    }
                    exec("DELETE FROM experience WHERE id=?", card.id)
                    return@styleOperation
                }
                val jobs = cardJobs(card)
                val edited =
                    when (action) {
                        "pause" -> {
                            check(card.status == "active") { "STALE" }
                            card.copy(status = "paused")
                        }
                        "confirm",
                        "edit",
                        "resume" -> {
                            val expected =
                                mapOf(
                                    "confirm" to "pending",
                                    "edit" to "active",
                                    "resume" to "paused",
                                )
                            check(
                                card.status == expected[action] &&
                                    validEvidence(card) &&
                                    !allowed("paused")
                            ) {
                                "STALE"
                            }
                            if (action == "confirm") check(card.consent == consent) { "STALE" }
                            fun field(key: String, old: String) =
                                args.optString(key, old).trim().also {
                                    require(it.length in 2..140 && it.none(Char::isISOControl)) {
                                        "LIMIT"
                                    }
                                }
                            val expires = args.optLong("expires", card.expires)
                            require(expires == 0L || expires > System.currentTimeMillis()) {
                                "STALE"
                            }
                            card.copy(
                                status = "active",
                                judgment = field("judgment", card.judgment),
                                action = field("method", card.action),
                                boundary = field("boundary", card.boundary),
                                expires = expires,
                            )
                        }
                        else -> error("invalid")
                    }
                publish(edited.copy(revision = card.revision + 1), jobs)
            }
        }
    }
