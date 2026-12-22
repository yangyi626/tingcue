// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class LearningProcessTest {
    @Test
    fun separateInterpretersReopenOneScopeWithoutCrossingIntoAnother() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val app = ins.targetContext.applicationContext as HermesApplication
        val port = app.learningPort
        val files = LearningFiles(app)
        val profile = UUID.randomUUID().toString()
        val scope = learningKey("one")
        val other = learningKey("two")
        val token = UUID.randomUUID().toString()
        val request = obj("token" to token)
        val pids = mutableSetOf<Int>()
        val marker = "QA give a short answer " + UUID.randomUUID().toString().take(8)
        fun entries(realm: String): Int {
            val user = java.io.File(files.locate(profile, realm, token), "memories/USER.md")
            return if (user.isFile) user.readLines().count { it.contains(marker) } else 0
        }
        try {
            val published =
                port.execute(
                    profile,
                    scope,
                    "publish",
                    obj("token" to token, "preferences" to jsonList(listOf(marker))),
                    { true },
                )
            val reopened = port.execute(profile, scope, "search", request, { true })
            val second = port.execute(profile, other, "publish", request, { true })
            assertEquals(published.getString("memory"), reopened.getString("memory"))
            assertNotEquals(published.getString("memory"), second.getString("memory"))
            for (row in listOf(published, reopened, second)) pids.add(row.getInt("pid"))
            assertEquals(3, pids.size)
            assertFalse(android.os.Process.myPid() in pids)
            assertEquals(skillHash(marker), reopened.getString("memory"))
            assertEquals(1, entries(scope))
            assertEquals(0, entries(other))
            // Inspect the legacy extractor while its disposable home is still open.
            // Deny its HTTP request before transport. Never read the real profile.
            val temp = app.freshStyleTestRoot()
            try {
                var isolated = false
                val denied = runCatching {
                    app.runStyle(
                        "I prefer a brief answer",
                        "en",
                        temp,
                        {
                            // Do not re-enter the synchronized interpreter from its HTTP callback.
                            val home =
                                temp.listFiles()!!.single {
                                    it.isDirectory && it.name.startsWith("tmp")
                                }
                            check(home.canonicalFile.parentFile == temp.canonicalFile)
                            isolated =
                                home
                                    .walkTopDown()
                                    .filter { it.isFile }
                                    .none { it.readText(Charsets.ISO_8859_1).contains(marker) }
                            false
                        },
                    ) {
                        "offline-placeholder"
                    }
                }
                assertTrue(denied.isFailure && isolated)
            } finally {
                temp.deleteRecursively()
            }
            ins.sendStatus(
                2,
                android.os.Bundle().apply {
                    putString(
                        "stream",
                        "NATIVE_HOME main=${android.os.Process.myPid()} workers=${pids.joinToString(",")} first=${scope.take(10)} entries=1 second=${other.take(10)} otherEntries=0 styleEntries=0",
                    )
                },
            )
            assertTrue(
                runCatching { port.execute(profile, scope, "publish", request, { false }) }
                    .isFailure
            )
            val tooLarge = UUID.randomUUID().toString()
            assertTrue(
                runCatching {
                        port.execute(
                            profile,
                            scope,
                            "publish",
                            obj(
                                "token" to tooLarge,
                                "preferences" to jsonList(listOf("x".repeat(1400))),
                            ),
                            { true },
                        )
                    }
                    .isFailure
            )
            assertFalse(files.locate(profile, scope, tooLarge).exists())
            assertEquals(
                reopened.getString("memory"),
                port.execute(profile, scope, "search", request, { true }).getString("memory"),
            )
            files.erase(profile, scope)
            assertFalse(files.locate(profile, scope, token).exists())
            assertTrue(files.locate(profile, other, token).isDirectory)
        } finally {
            files.erase(profile, scope)
            files.erase(profile, other)
        }
    }
}
