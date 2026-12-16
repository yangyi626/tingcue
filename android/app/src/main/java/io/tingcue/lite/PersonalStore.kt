// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal val profileKeys = listOf("occupation", "role", "duties", "goals", "limits")

// Use the Library writer and its transaction/lock. No second connection may race a
// migration, source deletion, profile update or consent change.
internal fun Library.createPersonalTables() {
    createCueFeedback()
    exec(
        """CREATE TABLE IF NOT EXISTS erase_job(
        id INTEGER PRIMARY KEY CHECK(id=1),scope TEXT NOT NULL,epoch INTEGER NOT NULL,step TEXT NOT NULL)"""
    )
    exec(
        """CREATE TABLE IF NOT EXISTS personal_profile(
        id INTEGER PRIMARY KEY CHECK(id=1), revision INTEGER NOT NULL DEFAULT 0,
        fields TEXT NOT NULL DEFAULT '{}', shared TEXT NOT NULL DEFAULT '[]',
        avatar TEXT NOT NULL DEFAULT '', welcomed INTEGER NOT NULL DEFAULT 0,
        since INTEGER NOT NULL)"""
    )
    exec(
        "INSERT OR IGNORE INTO personal_profile(id,since) VALUES(1,?)",
        System.currentTimeMillis().toString(),
    )
    exec(
        "CREATE TABLE IF NOT EXISTS personal_consent(feature TEXT PRIMARY KEY,enabled INTEGER NOT NULL,epoch INTEGER NOT NULL)"
    )
    exec(
        "CREATE TABLE IF NOT EXISTS personal_operation(id TEXT PRIMARY KEY, revision INTEGER NOT NULL)"
    )
    exec(
        "CREATE TABLE IF NOT EXISTS meeting_usage(meeting TEXT PRIMARY KEY REFERENCES meetings(id) ON DELETE CASCADE,samples INTEGER NOT NULL, interrupted INTEGER NOT NULL DEFAULT 0)"
    )
    exec(
        "CREATE TABLE IF NOT EXISTS tip_event(meeting TEXT REFERENCES meetings(id) ON DELETE CASCADE, turn INTEGER NOT NULL, displayed INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(meeting,turn))"
    )
    if (rows("PRAGMA table_info(tip_event)") { it.getText(1) }.none { it == "playback" })
        exec("ALTER TABLE tip_event ADD COLUMN playback TEXT NOT NULL DEFAULT ''")
    exec("UPDATE tip_event SET playback='INTERRUPTED' WHERE playback IN ('QUEUED','PLAYING')")
    exec(
        "UPDATE meeting_usage SET interrupted=1 WHERE meeting IN (SELECT id FROM meetings WHERE state='active')"
    )
}

internal fun Library.allowed(name: String) =
    readRows("SELECT enabled FROM personal_consent WHERE feature=?", name) { it.getLong(0) == 1L }
        .firstOrNull() == true

internal fun Library.checkpoint(meeting: String, total: Long) =
    synchronized(this) {
        if (total > 0)
            exec(
                """INSERT INTO meeting_usage(meeting,samples)
        SELECT id,? FROM meetings WHERE id=? AND state='active'
        ON CONFLICT(meeting) DO UPDATE SET samples=max(samples,excluded.samples)""",
                total.toString(),
                meeting,
            )
    }

internal fun Library.tipVisible(meeting: String, turn: Int) =
    synchronized(this) {
        exec(
            """INSERT INTO tip_event(meeting,turn,displayed)
        SELECT id,?,1 FROM meetings WHERE id=?
        ON CONFLICT(meeting,turn) DO UPDATE SET displayed=1""",
            turn.toString(),
            meeting,
        )
    }

/** Native playback state is independent of visibility and never a claim of earbud audibility. */
internal fun Library.tipPlayback(meeting: String, turn: Int, status: String) =
    synchronized(this) {
        require(status in setOf("QUEUED", "PLAYING", "PLAYED", "FAILED", "INTERRUPTED"))
        exec(
            """INSERT INTO tip_event(meeting,turn,playback) SELECT id,?,? FROM meetings WHERE id=?
        ON CONFLICT(meeting,turn) DO UPDATE SET playback=excluded.playback
        WHERE tip_event.playback IN ('','QUEUED','PLAYING')""",
            turn.toString(),
            status,
            meeting,
        )
    }

internal fun Library.usage() =
    readRows(
            """SELECT (SELECT since FROM personal_profile), count(*), coalesce(sum(samples),0),
        coalesce(sum((SELECT count(*) FROM tip_event WHERE meeting=m.id AND displayed=1)),0),
        coalesce(sum(interrupted),0)
        FROM meetings m JOIN meeting_usage u ON m.id=u.meeting WHERE m.state<>'active' AND samples>0"""
        ) {
            obj(
                "since" to it.getLong(0),
                "meetings" to it.getLong(1),
                "ms" to it.getLong(2) / 16,
                "tips" to it.getLong(3),
                "interrupted" to it.getLong(4),
            )
        }
        .single()

internal class PersonalStore(
    private val context: Context,
    private val library: Library,
    private val avatars: File = File(context.noBackupFilesDir, "avatars"),
) {
    private val prefix = "data:image/jpeg;base64,"

    private fun avatarData(bytes: ByteArray) = prefix + Base64.encodeToString(bytes, Base64.NO_WRAP)

    fun crop(uri: Uri): String {
        require(uri.scheme == "content")
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri).use {
            BitmapFactory.decodeStream(it, null, options)
        }
        require(options.outWidth in 1..16384 && options.outHeight in 1..16384) { "LIMIT" }
        options.inJustDecodeBounds = false
        while (
            maxOf(options.outWidth, options.outHeight) / options.inSampleSize.coerceAtLeast(1) >
                1024
        ) options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
        val bitmap =
            requireNotNull(
                context.contentResolver.openInputStream(uri).use {
                    BitmapFactory.decodeStream(it, null, options)
                }
            )
        val size = minOf(bitmap.width, bitmap.height)
        val center =
            Bitmap.createBitmap(
                bitmap,
                (bitmap.width - size) / 2,
                (bitmap.height - size) / 2,
                size,
                size,
            )
        val scaled = Bitmap.createScaledBitmap(center, 256, 256, true)
        val result = ByteArrayOutputStream()
        check(scaled.compress(Bitmap.CompressFormat.JPEG, 88, result))
        scaled.recycle()
        center.recycle()
        bitmap.recycle()
        return avatarData(result.toByteArray())
    }

    private fun activeAvatar() =
        library.rows("SELECT avatar FROM personal_profile") { it.getText(0) }.single()

    private fun cleanup() {
        val active = activeAvatar()
        avatars.listFiles()?.filter { it.name != active }?.forEach { it.delete() }
    }

    private fun changeAvatar(data: String) {
        if (data.isEmpty()) {
            library.exec("UPDATE personal_profile SET avatar=''")
            return
        }
        require(data.startsWith(prefix) && data.length <= 150000) { "LIMIT" }
        val bytes = Base64.decode(data.removePrefix(prefix), Base64.NO_WRAP)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth == 256 && bounds.outHeight == 256)
        val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        avatars.mkdirs()
        val file = File(avatars, UUID.randomUUID().toString() + ".jpg")
        file.outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it))
            it.fd.sync()
        }
        bitmap.recycle()
        library.exec("UPDATE personal_profile SET avatar=?", file.name)
    }

    fun get(): JSONObject =
        synchronized(library) {
            cleanup()
            val profile =
                library
                    .rows("SELECT revision,fields,shared,avatar,welcomed FROM personal_profile") {
                        val photo = File(avatars, it.getText(3))
                        obj(
                            "revision" to it.getLong(0),
                            "fields" to JSONObject(it.getText(1)),
                            "shared" to JSONArray(it.getText(2)),
                            "avatar" to if (photo.isFile) avatarData(photo.readBytes()) else "",
                            "welcomed" to (it.getLong(4) == 1L),
                        )
                    }
                    .single()
            val flags = obj()
            library.rows("SELECT feature,enabled FROM personal_consent") {
                flags.put(it.getText(0), it.getLong(1) == 1L)
            }
            profile.put("flags", flags)
        }

    fun save(args: JSONObject, consent: Boolean): JSONObject =
        synchronized(library) {
            val op = UUID.fromString(args.getString("opId")).toString()
            if (
                library
                    .rows("SELECT revision FROM personal_operation WHERE id=?", op) {
                        it.getLong(0)
                    }
                    .isNotEmpty()
            )
                return@synchronized get()
            val feature = if (consent) args.getString("feature") else ""
            val enabled = consent && args.getBoolean("enabled")
            val revoke = consent && (if (feature == "paused") enabled else !enabled)
            try {
                library.transaction {
                    val old = get()
                    val revision = old.getLong("revision")
                    check(revoke || revision == args.getLong("expectedRevision")) { "STALE" }
                    if (consent) {
                        library.experienceEpoch.incrementAndGet()
                        require(feature in setOf("profile", "paused"))
                        library.exec(
                            """INSERT INTO personal_consent(feature,enabled,epoch) VALUES(?,?,1)
                        ON CONFLICT(feature) DO UPDATE SET enabled=excluded.enabled,epoch=epoch+1""",
                            feature,
                            if (enabled) "1" else "0",
                        )
                        // A pause can split a meeting. Never replay its paused turns as
                        // learning input when the user resumes or an offline archive retries.
                        // Prior completed jobs keep their own authorization.
                        if (feature == "paused" && enabled) library.pauseStudy()
                        if (feature == "paused" && enabled)
                            library.exec(
                                """DELETE FROM meeting_style WHERE meeting IN (
                                    SELECT id FROM meetings WHERE state='active'
                                )"""
                            )
                    } else {
                        val fields = old.getJSONObject("fields")
                        args.optJSONObject("fields")?.let { patch ->
                            for (key in patch.keys()) {
                                require(key in profileKeys || key == "nickname")
                                val text = (patch.get(key) as String).trim()
                                require(
                                    text.codePointCount(0, text.length) <=
                                        if (key == "nickname") 24 else 120
                                ) {
                                    "LIMIT"
                                }
                                fields.put(key, text)
                            }
                        }
                        val shared = args.optJSONArray("shared") ?: old.getJSONArray("shared")
                        val keys = (0 until shared.length()).map { shared.getString(it) }.distinct()
                        require(keys.all { it in profileKeys })
                        library.exec(
                            "UPDATE personal_profile SET fields=?,shared=?,welcomed=1",
                            fields.toString(),
                            jsonList(keys.filter { fields.optString(it).isNotBlank() }).toString(),
                        )
                        if (args.has("avatar")) changeAvatar(args.getString("avatar"))
                    }
                    library.exec("UPDATE personal_profile SET revision=revision+1")
                    library.exec(
                        "INSERT INTO personal_operation VALUES(?,?)",
                        op,
                        (revision + 1).toString(),
                    )
                }
            } finally {
                cleanup()
            }
            get()
        }

    fun storage(): JSONObject {
        fun File.bytes() = walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val recordings = File(context.filesDir, "recordings").bytes()
        val docs =
            context
                .getDatabasePath("tingcue.db")
                .parentFile
                ?.listFiles()
                ?.filter { it.name.startsWith("tingcue.db") }
                ?.sumOf { it.length() } ?: 0L
        val extras =
            context.filesDir.listFiles()?.filter { it.name != "recordings" }?.sumOf { it.bytes() }
                ?: 0L
        val models =
            listOf(
                    "speaker/campplus.onnx",
                    "vad/silero_vad.onnx",
                    "overlap/segment.onnx",
                    "denoise/gtcrn_simple.onnx",
                )
                .sumOf { path -> context.assets.openFd(path).use { it.length } }
        return obj(
            "recordings" to recordings,
            "documents" to docs,
            "avatars" to avatars.bytes(),
            "models" to models,
            "other" to extras,
            "audioCount" to library.readRows(recordingCountSql) { it.getLong(0) }.single(),
        )
    }
}

// An interruption can leave a file or waveform without a registered segment.
// Use the same set for the storage button, impact preview, and deletion.
private const val erasableAudio = "status IN ('ready','interrupted','deleting')"
private const val recordingCountSql =
    "SELECT (SELECT count(*) FROM recordings WHERE $erasableAudio)+(SELECT count(*) FROM removed_audio)"

/** Short-lived, one-time handles. SQLite total_changes is for this writer only. */
internal class EraseTickets(
    private val library: Library,
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    private data class Ticket(
        val scope: String,
        val token: String,
        val changes: Long,
        val deadline: Long,
    )

    private var last: Ticket? = null

    private fun changes() = library.rows("SELECT total_changes()") { it.getLong(0) }.single()

    fun preview(scope: String) =
        synchronized(library) {
            require(scope in listOf("recordings", "profile", "all", "voiceHistory"))
            if (scope == "recordings" || scope == "all")
                check(
                    library
                        .rows("SELECT 1 FROM recordings WHERE status='writing' LIMIT 1") { true }
                        .isEmpty()
                ) {
                    "BUSY"
                }
            val ticket = Ticket(scope, UUID.randomUUID().toString(), changes(), clock() + 60000)
            fun count(table: String) =
                library.rows("SELECT count(*) FROM $table") { it.getLong(0) }.single()
            val preview =
                if (scope == "voiceHistory") {
                    obj(
                        "token" to ticket.token,
                        "labels" to count("turn_attribution WHERE identity<>'UNKNOWN'"),
                        "learned" to
                            count("personal_memory WHERE origin='derived' AND status<>'pending'") +
                                count("pref_metadata WHERE doc IS NOT NULL") +
                                count("experience WHERE current=1 AND status<>'pending'"),
                        "drafts" to
                            count(
                                "followups WHERE status='draft' AND id IN (SELECT task FROM commitment)"
                            ),
                        "candidates" to
                            count("style_candidates") +
                                count("experience WHERE current=1 AND status='pending'") + count("skill_draft") +
                                count("personal_memory WHERE status='pending' AND origin='derived'"),
                    )
                } else
                    obj(
                        "token" to ticket.token,
                        "scope" to scope,
                        "meetings" to count("meetings"),
                        "tasks" to count("followups"),
                        "documents" to count("docs WHERE kind<>'meeting'"),
                        "memories" to
                            count("personal_memory WHERE status<>'pending'") + count("prefs") +
                                count("experience WHERE current=1 AND status<>'pending'"),
                        "candidates" to
                            count("style_candidates") +
                                count("experience WHERE current=1 AND status='pending'") + count("skill_draft") +
                                count("personal_memory WHERE status='pending'"),
                        "recordings" to library.rows(recordingCountSql) { it.getLong(0) }.single(),
                    )
            last = ticket
            preview
        }

    fun consume(scope: String, token: String) =
        synchronized(library) {
            val ticket = last ?: error("STALE")
            last = null
            check(
                ticket.scope == scope &&
                    ticket.token == token &&
                    clock() < ticket.deadline &&
                    changes() == ticket.changes
            ) {
                "STALE"
            }
        }
}

internal fun Library.eraseUserProfile() =
    synchronized(this) {
        transaction {
            eraseExperiences()
            eraseHermesSettings()
            exec("DELETE FROM cue_feedback")
            for (table in
                listOf(
                    "pref_metadata",
                    "prefs",
                    "style_candidates",
                    "meeting_style",
                    "turn_attribution",
                    "personal_memory",
                    "decision_signal",
                    "personal_consent",
                    "learning_event",
                    "analyzed_turn",
                    "personal_operation",
                    "commitment",
                )) {
                exec("DELETE FROM " + table)
            }
            exec("DELETE FROM tip_source WHERE kind<>'doc'")
            exec(
                "UPDATE personal_profile SET revision=revision+1,fields='{}',shared='[]',avatar='',welcomed=0"
            )
        }
    }

internal fun Library.eraseRecordings() =
    synchronized(this) {
        val recordings =
            rows("SELECT meeting FROM recordings WHERE $erasableAudio") { it.getText(0) }
        var failed = 0
        recordings.forEach { id -> runCatching { deleteAudio(id) }.onFailure { failed++ } }
        check(retryAudioRemovals() && failed == 0) { "recordingFailed" }
    }
