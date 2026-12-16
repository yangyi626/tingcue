// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.Context
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import org.json.JSONObject

/** Private, bounded IPC. Never expose the operation or its payload as a WebView command. */
internal interface LearningPort {
    fun execute(
        profile: String,
        scope: String,
        operation: String,
        payload: JSONObject,
        current: () -> Boolean,
        exchange: (String) -> String = { error("UNSUPPORTED") },
    ): JSONObject
}

/**
 * The SQLite projection row is the authoritative commit pointer. Work never writes over an active
 * version. Reopening a pending job first discards incomplete work for that scope.
 */
internal class LearningFiles(context: Context) {
    private val base = context.noBackupFilesDir.toPath().resolve("hermes").resolve("v1")
    private val opaque = Regex("[0-9a-f]{64}")

    private fun directory(profile: String, scope: String): File {
        require(UUID.fromString(profile).toString() == profile && opaque.matches(scope))
        val path = base.resolve(profile).resolve(scope)
        var parent = path
        while (parent != base.parent.parent) {
            check(!Files.isSymbolicLink(parent)) { "UNSAFE_PATH" }
            parent = parent.parent
        }
        return path.toFile()
    }

    private fun remove(file: File) {
        if (!Files.isSymbolicLink(file.toPath()) && file.isDirectory) {
            for (child in file.listFiles() ?: error("CLEANUP_PENDING")) remove(child)
        }
        Files.deleteIfExists(file.toPath())
    }

    fun erase(profile: String, scope: String) = remove(directory(profile, scope))

    fun locate(profile: String, scope: String, token: String): File {
        require(UUID.fromString(token).toString() == token)
        val dir = File(directory(profile, scope), token)
        check(!Files.isSymbolicLink(dir.toPath())) { "UNSAFE_PATH" }
        return dir
    }

    /**
     * Reject linked databases as well as nested memory files before starting the interpreter.
     * walkFileTree does not follow links. Cleanup deletes the link, never its target.
     */
    fun readable(profile: String, scope: String, token: String): File {
        val root = locate(profile, scope, token)
        check(root.isDirectory) { "STORAGE" }
        Files.walkFileTree(
            root.toPath(),
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    check(attrs.isRegularFile && !attrs.isSymbolicLink) { "UNSAFE_PATH" }
                    return FileVisitResult.CONTINUE
                }
            },
        )
        return root
    }

    fun trim(profile: String, scope: String, keep: String) {
        val saved = locate(profile, scope, keep)
        check(saved.isDirectory)
        for (child in saved.parentFile!!.listFiles() ?: error("CLEANUP_PENDING")) {
            if (child != saved) remove(child)
        }
    }

    fun <T> stage(profile: String, scope: String, token: String, write: (File) -> T): T {
        val target = locate(profile, scope, token)
        val dir = target.parentFile!!
        check(dir.isDirectory || dir.mkdirs()) { "STORAGE" }
        val partial = File(dir, ".writing")
        remove(partial)
        check(!target.exists()) { "STALE" }
        check(partial.mkdir()) { "STORAGE" }
        try {
            val value = write(partial)
            Files.move(
                partial.toPath(),
                target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
            return value
        } finally {
            remove(partial)
        }
    }

    // A model never sees the real profile. Disposable jobs have no published location.
    fun <T> temporary(profile: String, scope: String, work: (File) -> T): T {
        val dir = File(directory(profile, scope), ".review")
        remove(dir)
        check(dir.mkdirs()) { "STORAGE" }
        return try {
            work(dir)
        } finally {
            remove(dir)
        }
    }

    fun clearTemporary(profile: String, scope: String) {
        for (name in listOf(".review", ".writing")) remove(File(directory(profile, scope), name))
    }
}
