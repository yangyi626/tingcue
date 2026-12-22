// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.atomic.AtomicLong

/**
 * No transcript, title, role or method file survives compilation. One voice cache per approval,
 * realm, consent epoch and meeting. A replacement never shares a previous cache.
 */
internal class LiveSkillBook(
    val scope: DeliveryScope,
    val apply: Boolean,
    hits: List<MethodHit>,
    epoch: AtomicLong,
    version: Long,
    authorized: () -> Boolean,
) {
    val snapshot = DeliverySnapshot(scope, hits, epoch, version, authorized)
    private val voices = hits.associateWith { SessionVoice() }

    fun voice(hit: MethodHit) = voices.getValue(hit)

    fun close() = voices.values.forEach { it.close() }
}

private data class ProjectedSkill(
    val hit: MethodHit,
    val realm: String,
    val token: String,
    val digest: String,
    val profile: String,
    val fingerprint: String,
    val prior: MethodSource,
) {
    // Verify the published native file against both the approval and the closed grammar.
    // Never read unconstrained model text into a live prompt.
    fun verified(files: LearningFiles, lang: String): Boolean =
        runCatching {
                if (
                    hit.method !in hit.goal.phrasings(lang) ||
                        hit.boundary != deliveryBoundary(lang) ||
                        hit.method.length + hit.boundary.length > 120
                )
                    return false
                val expected = hit.goal.skillText(lang, hit.method)
                if (digest != skillHash(expected)) return false
                val dir = files.locate(profile, realm, token)
                val skills = File(dir, "skills").toPath()
                val name = skills.resolve("tc-delivery-review")
                val entry = name.resolve("SKILL.md")
                val noLinks = LinkOption.NOFOLLOW_LINKS
                Files.isDirectory(skills, noLinks) &&
                    Files.isDirectory(name, noLinks) &&
                    Files.isRegularFile(entry, noLinks) &&
                    name.toFile().list()?.contentEquals(arrayOf("SKILL.md")) == true &&
                    Files.size(entry) in 1L..4096L &&
                    Files.newInputStream(entry, noLinks).buffered().use {
                        val bytes = expected.toByteArray()
                        bytes.all { byte -> it.read() == (byte.toInt() and 255) } && it.read() == -1
                    }
            }
            .getOrDefault(false)
}

/**
 * Called once on an I/O thread. Observe the pin identity as well as the display project. Every
 * required exchange must still have its exact, manually attributed pair of turns. Neither Python
 * nor a long scan of the meeting archive is needed here.
 */
private fun Library.verifiedMethods(
    meeting: MeetingScope,
    scene: String,
    lang: String,
    temporaryRole: String,
    version: Long = experienceEpoch.get(),
    authorized: () -> Boolean,
): VerifiedMethods? {
    if (
        meeting.pin.isBlank() ||
            meeting.project.isBlank() ||
            meeting.pinProject != meeting.project ||
            !authorized() ||
            version != experienceEpoch.get()
    )
        return null
    val scope = DeliveryScope(meeting.project, scene, lang)
    val use =
        readRows(
                """SELECT h.apply_methods FROM hermes_settings h
        JOIN docs d ON d.id=? AND d.enabled=1 AND d.project=?
        WHERE (h.apply_methods=1 OR h.keep=1)
        AND NOT EXISTS(SELECT 1 FROM personal_consent WHERE feature='paused' AND enabled=1)
        AND NOT EXISTS(SELECT 1 FROM erase_job)""",
                meeting.pin,
                meeting.project,
            ) {
                it.getLong(0) == 1L
            }
            .singleOrNull() ?: return null
    val role = learningRole(temporaryRole)
    if (!authorized() || version != experienceEpoch.get()) return null
    val realms = DeliveryCheck.entries.associateWith { scope.learningRealm(meeting.pin, role, it) }
    val records =
        readRows(
            """SELECT e.id,e.revision,e.consent,h.epoch,e.goal,e.action,e.boundary,e.expires,
            j.doc,j.version,j.n,j.revision,e.realm,p.locator,p.digest,p.profile,
            j.signal,j.body,j.fingerprint,j.id,sp.digest,j.prior,j.prior_revision
        FROM experience e
        JOIN hermes_projection p ON p.scope=e.realm AND p.kind='skill' AND p.object_id=e.id AND p.revision=e.revision
        JOIN hermes_settings h ON h.epoch=p.consent AND h.profile=p.profile
        JOIN skill_revision s ON s.item=e.id AND s.revision=e.revision AND s.digest=p.digest AND s.owner IN ('user','agent')
        JOIN experience_evidence x ON x.item=e.id AND x.revision=e.revision
        JOIN current_observation j ON j.id=x.job AND j.stage='observed' AND j.extractor=2 AND j.role='support'
            AND j.project=e.project AND j.scene=e.scene AND j.lang=e.lang AND j.goal=e.goal
        JOIN review_run r ON r.job=j.id AND r.scope=e.realm AND r.stage='observed'
        JOIN hermes_session m ON m.doc=j.doc AND m.anchor=? AND m.role_key=? AND m.epoch=j.consent
        LEFT JOIN hermes_projection sp ON sp.scope=e.realm AND sp.profile=h.profile AND sp.kind='session'
            AND sp.object_id=j.id AND sp.revision=j.revision AND sp.consent=h.epoch
        WHERE e.current=1 AND e.status='active' AND e.project=? AND e.scene=? AND e.lang=?
        AND e.realm IN (${realms.values.joinToString { "?" }})
        AND (e.expires=0 OR e.expires>?)
        AND NOT EXISTS(SELECT 1 FROM hermes_sync WHERE scope=e.realm)
        AND NOT EXISTS(SELECT 1 FROM review_run a JOIN current_observation b ON b.id=a.job
            WHERE a.scope=e.realm AND b.role='counter' AND b.stage NOT IN ('invalid','ignored'))
        AND (h.keep=0 OR j.consent<>h.epoch OR sp.locator=p.locator)
        AND $CLEAN_EXCHANGE
        AND (SELECT count(*) FROM experience_evidence proof
            WHERE proof.item=e.id AND proof.revision=e.revision)=2
        ORDER BY e.id,j.n DESC LIMIT 6""",
            meeting.pin,
            role,
            meeting.project,
            scene,
            lang,
            *realms.values.toTypedArray(),
            System.currentTimeMillis().toString(),
        ) {
            val signal = it.getText(16)
            val body = it.getText(17)
            val fingerprint = it.getText(18)
            if (
                !matchesObservation(signal, body, it.getText(4), false, fingerprint) ||
                    (!it.isNull(20) &&
                        it.getText(20) != learningKey("session", it.getText(19), signal, body))
            )
                return@readRows null
            ProjectedSkill(
                MethodHit(
                    it.getText(0),
                    it.getLong(1),
                    it.getLong(2),
                    it.getLong(3),
                    DeliveryCheck.valueOf(it.getText(4)),
                    it.getText(5),
                    it.getText(6),
                    MethodSource(it.getText(8), it.getLong(9), it.getLong(10), it.getLong(11)),
                    it.getLong(7),
                ),
                it.getText(12),
                it.getText(13),
                it.getText(14),
                it.getText(15),
                fingerprint,
                MethodSource(it.getText(8), it.getLong(9), it.getLong(21), it.getLong(22)),
            )
        }
    val files = LearningFiles(appContext)
    val hits =
        // At most three goals and two proofs per goal. Drop both if either failed validation.
        records
            .filterNotNull()
            .groupBy { it.realm }
            .values
            .filter { proofs ->
                if (proofs.size != 2) return@filter false
                val (a, b) = proofs
                a.hit.id == b.hit.id &&
                    a.hit.revision == b.hit.revision &&
                    a.fingerprint != b.fingerprint &&
                    a.hit.source.doc != b.hit.source.doc &&
                    realms[a.hit.goal] == a.realm &&
                    synchronized(this) {
                        currentSkill(a.realm)?.let { card ->
                            card.id == a.hit.id &&
                                card.revision == a.hit.revision &&
                                validSkill(card)
                        } == true
                    } &&
                    a.verified(files, lang)
            }
    if (!authorized() || version != experienceEpoch.get()) return null
    return VerifiedMethods(scope, use, hits)
}

private data class VerifiedMethods(
    val scope: DeliveryScope,
    val use: Boolean,
    val proofs: List<List<ProjectedSkill>>,
)

// Validate the exact anchor on the preparation worker. This permits only the independently
// approved method, never a raw transcript, a cross-document fact or a LEARN-only observation.
private fun Library.permitsMethodAnchor(frame: LiveMemory.Frame, pin: String): Boolean {
    if (!frame.managed) return true
    val scope = frame.scope ?: return false
    if (scope.pinnedDocId != null && scope.pinnedDocId != pin) return false
    return rows(
            """SELECT 1 FROM mc_profile p JOIN mc_grant g ON g.project=p.selected
            JOIN mc_source s ON s.doc=g.doc AND s.project=g.project AND s.version=g.version
            JOIN docs d ON d.id=g.doc AND d.updated=g.version
            WHERE p.enabled=1 AND g.doc=? AND g.project=? AND d.enabled=1 AND s.blocked=0""",
            pin,
            scope.projectId,
        ) { true }.singleOrNull() == true
}

internal fun Library.liveSkills(
    meeting: MeetingScope,
    scene: String,
    lang: String,
    temporaryRole: String,
    version: Long = experienceEpoch.get(),
    authorized: () -> Boolean,
): LiveSkillBook? {
    val frame = live.frame
    if (!permitsMethodAnchor(frame, meeting.pin)) return null
    fun current() = authorized() && frame.current() &&
        (!frame.managed || System.currentTimeMillis() < frame.expiry)
    val methods =
        verifiedMethods(meeting, scene, lang, temporaryRole, version, ::current) ?: return null
    return LiveSkillBook(
        methods.scope,
        methods.use,
        methods.proofs.map { it.first().hit },
        experienceEpoch,
        version,
        ::current,
    )
}

// Prepare off the live path. The trusted store resolves both exact turns in each exchange.
// The two epoch readers and session authorization must be in-memory on the live path.
internal fun Library.methodLookup(
    bound: ProjectScope,
    epoch: Long,
    preparedAtMs: Long,
    expiresAtMs: Long,
    policy: MemoryPolicy,
    currentEpoch: (String) -> Long,
    resolve: (MethodSource) -> EvidenceRef?,
    authorized: () -> Boolean,
): MethodLookup {
    val empty = MethodLookup { _, _, _ -> null }
    val version = experienceEpoch.get()
    val frame = live.frame
    fun current() =
        frame.current() && authorized() && currentEpoch(bound.projectId) == epoch &&
            experienceEpoch.get() == version
    return runCatching {
            val pin = bound.pinnedDocId ?: return empty
            if (
                (frame.managed && (frame.scope?.projectId != bound.projectId ||
                    expiresAtMs > frame.expiry || !permitsMethodAnchor(frame, pin))) ||
                bound.use != MemoryUse.LIVE ||
                    !bound.projectId.matches(Regex("[A-Za-z0-9_-]{1,96}")) ||
                    epoch < 0 ||
                    preparedAtMs >= expiresAtMs ||
                    !current()
            )
                return empty
            val methods =
                verifiedMethods(
                    MeetingScope(bound.displayName, pin, bound.displayName),
                    bound.scene.name.lowercase(),
                    bound.language.name.lowercase(),
                    bound.role,
                    version,
                    ::current,
                ) ?: return empty
            if (!methods.use) return empty
            // No question/goal in MethodLookup. Never break an ambiguous tie by row order.
            val proofs = methods.proofs.singleOrNull() ?: return empty
            val roots = mutableSetOf<String>()
            for (proof in proofs) {
                val hit = proof.hit
                val source = hit.source
                val root =
                    synchronized(this) {
                        studyPair(
                                source.doc,
                                source.turn,
                                source.revision,
                                MemoryVersion(hit.id, hit.revision),
                            )
                            ?.root
                    } ?: return empty
                val pair =
                    listOf(proof.prior, proof.hit.source).map { source ->
                        val ref = resolve(source) ?: return empty
                        if (
                            ref.rootId != root ||
                                ref.docId != source.doc ||
                                ref.sourceVersion != source.version ||
                                ref.turn !=
                                    MemoryVersion(source.turn.toString(), source.revision) ||
                                policy.check(bound, ref, epoch, preparedAtMs) !=
                                    MemoryDecision.Allow
                        )
                            return empty
                        ref.rootId
                    }
                if (pair.first() != pair.last() || !roots.add(pair.first())) return empty
            }
            val hit = proofs.first().hit
            val approved = MemoryVersion(hit.id, hit.revision)
            val deadline = if (hit.expires == 0L) expiresAtMs else minOf(expiresAtMs, hit.expires)
            if (!current()) return empty
            MethodLookup { scope, requested, now ->
                approved.takeIf {
                    scope == bound &&
                        requested == epoch &&
                        now in preparedAtMs until deadline &&
                        runCatching { current() }.getOrDefault(false)
                }
            }
        }
        .getOrDefault(empty)
}
