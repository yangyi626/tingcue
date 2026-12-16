// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject

// Feedback belongs to the original archived cue. Never copy its contents or infer adoption
// from playback, a later transcript, or a positive rating.
internal fun Library.createCueFeedback() {
    exec(
        """CREATE TABLE IF NOT EXISTS cue_feedback(
        n INTEGER PRIMARY KEY REFERENCES turns(n) ON DELETE CASCADE,
        rating TEXT NOT NULL CHECK(rating IN ('','helpful','known','irrelevant')),
        adopted INTEGER NOT NULL CHECK(adopted IN (0,1)))"""
    )
}

private const val archivedCue =
    """ FROM turns t JOIN meetings m ON t.meeting=m.id
    JOIN docs d ON d.id=m.id AND d.enabled=1
    LEFT JOIN cue_feedback f ON f.n=t.n
    WHERE t.role='coach' AND m.state='archived' AND trim(t.body)<>'' """

internal fun Library.recentCues() =
    jsonList(
        rows(
            """SELECT t.n,m.id,d.title,CASE WHEN m.started>0 THEN m.started ELSE d.created END,t.body,coalesce(f.rating,''),coalesce(f.adopted,0)
            $archivedCue ORDER BY t.n DESC LIMIT 20"""
        ) {
            obj(
                "turn" to it.getLong(0),
                "meeting" to it.getText(1),
                "title" to it.getText(2),
                "started" to it.getLong(3),
                "text" to it.getText(4),
                "rating" to it.getText(5),
                "adopted" to (it.getLong(6) == 1L),
                "skill" to cueSkill(it.getLong(0)),
            )
        }
    )

internal fun Library.rateCue(args: JSONObject) =
    synchronized(this) {
        val rating = args.getString("rating")
        require(rating in setOf("", "helpful", "known", "irrelevant"))
        val adopted = args.getBoolean("adopted")
        val n = args.getLong("turn").toString()
        transaction {
            check(rows("SELECT 1 FROM erase_job") { true }.isEmpty()) { "BUSY" }
            check(
                rows("SELECT 1 $archivedCue AND t.n=? AND m.id=?", n, args.getString("meeting")) {
                        true
                    }
                    .singleOrNull() == true
            ) {
                "STALE"
            }
            check(cueSkill(n.toLong()) == null) { "STALE" }
            if (rating.isBlank() && !adopted) exec("DELETE FROM cue_feedback WHERE n=?", n)
            else
                exec(
                    "INSERT OR REPLACE INTO cue_feedback(n,rating,adopted) VALUES(?,?,?)",
                    n,
                    rating,
                    if (adopted) "1" else "0",
                )
        }
        recentCues()
    }

// One consistent snapshot. A meeting is counted once even when it supports several records.
// Only current, verified evidence is resolved. Manual entries do not acquire fictitious sources.
internal fun Library.twinCenter(consent: Long, lab: Boolean) =
    synchronized(this) {
        check(rows("SELECT 1 FROM erase_job") { true }.isEmpty()) { "BUSY" }
        val items = mutableListOf<JSONObject>()
        val styles = preferenceDetails()
        for (i in styles.length() - 1 downTo 0) {
            val rule = styles.getJSONObject(i)
            if (rule.getBoolean("derived") && rule.getJSONArray("sources").length() == 0) continue
            items.add(
                rule
                    .put("kind", "style")
                    .put("id", rule.getString("uid"))
                    .put("status", if (rule.getBoolean("active")) "active" else "paused")
            )
        }
        if (consent >= 0) {
            for (group in styleGroups(consent)) items.add(
                group.describe().put("kind", "style").put("status", "pending").put("revision", 0)
            )
        }
        val memory = memories()
        for (i in 0 until memory.length()) {
            val item = memory.getJSONObject(i)
            if (item.getString("status") == "invalid") continue
            if (item.getString("origin") == "derived" && item.getJSONArray("sources").length() < 2)
                continue
            if (
                item.getString("status") == "pending" &&
                    (consent < 0 || !canConfirmMemory(item.getString("id"), consent))
            )
                continue
            items.add(item.put("text", item.remove("body")))
        }
        if (lab) {
            for (card in
                cards(
                    "current=1 AND realm='' AND status IN ('pending','active','paused') AND (expires=0 OR expires>?)",
                    System.currentTimeMillis().toString(),
                )) {
                if (card.status == "pending" && (consent < 0 || card.consent != consent)) continue
                if (!validEvidence(card)) continue
                val proof =
                    rows(
                        """SELECT j.doc,j.title,j.body FROM current_observation j JOIN experience_evidence e
                    ON e.job=j.id WHERE e.item=? AND e.revision=? ORDER BY j.started DESC""",
                        card.id,
                        card.revision.toString(),
                    ) {
                        obj(
                            "doc" to it.getText(0),
                            "title" to it.getText(1),
                            "sample" to it.getText(2),
                        )
                    }
                items.add(
                    obj(
                        "kind" to "method",
                        "id" to card.id,
                        "revision" to card.revision,
                        "status" to card.status,
                        "text" to card.action,
                        "project" to card.scope.project,
                        "scene" to card.scope.scene,
                        "lang" to card.scope.lang,
                        "boundary" to card.boundary,
                        "derived" to true,
                        "sources" to jsonList(proof),
                    )
                )
            }
        }
        obj("items" to jsonList(items), "tips" to recentCues())
    }
