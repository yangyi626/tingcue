// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Disposable upgrade install only. The WebView runs the APK assets and the production bridge. */
internal class NativeStudyWebViewTest : ReviewFixture() {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private lateinit var web: WebView
    private val dialog = "Array.from(document.querySelectorAll('dialog[open]')).pop()"
    private val goal = DeliveryCheck.ROLLBACK
    private val phrases = goal.phrasings("zh")

    private fun report(message: String) =
        ins.sendStatus(2, Bundle().apply { putString("stream", message) })

    private fun createDraft() {
        val pin = makeAnchor()
        val tool =
            obj(
                "name" to "skill_manage",
                "arguments" to
                    obj(
                            "name" to "tc-delivery-review",
                            "action" to "create",
                            "content" to goal.skillText("zh", phrases.first()),
                        )
                        .toString(),
            )
        for ((i, text) in listOf("谁负责回滚？", "谁来确认回滚预案？").withIndex()) {
            val turn = record(text, pin = pin)
            val reply = contract(turn)
            assertTrue(approve(turn))
            var calls = 0
            val worker = experiment {
                calls++
                if (i == 1 && calls == 1) answer("", tool) else answer(reply)
            }
            assertTrue(worker.step { true })
            assertEquals("observed", states().last())
            assertEquals(i + 1, calls)
        }
    }

    private fun js(expr: String): String {
        val ready = CountDownLatch(1)
        var result = ""
        ins.runOnMainSync {
            web.evaluateJavascript(expr) {
                result = it
                ready.countDown()
            }
        }
        check(ready.await(4, TimeUnit.SECONDS))
        return result
    }

    private fun waitFor(expr: String) {
        val start = SystemClock.elapsedRealtime()
        while (js("!!($expr)") != "true") {
            check(SystemClock.elapsedRealtime() - start < 10000) {
                "Missing $expr in " + js("document.body.innerText.slice(-450)")
            }
            SystemClock.sleep(120)
        }
    }

    private fun click(selector: String, twice: Boolean = false) {
        waitFor(selector)
        val again = if (twice) "el.click();" else ""
        assertEquals(
            "true",
            js(
                "(()=>{const el=$selector;el.scrollIntoView({block:'center'});if(el.disabled)return false;el.click();$again return true})()"
            ),
        )
        SystemClock.sleep(650)
    }

    private fun button(label: String) =
        "Array.from($dialog.querySelectorAll('button')).find(b=>b.innerText.trim()==='$label')"

    private fun board() {
        click(
            "Array.from(document.querySelectorAll('nav button')).find(b=>b.innerText.trim()==='我的')"
        )
        click("document.querySelector('.studyEntry')")
    }

    private fun openDraft() {
        click("$dialog.querySelector('button.studyCard')")
        waitFor("$dialog.querySelectorAll('article.studyPaper button.studyLink').length===2")
    }

    private fun review() {
        board()
        click(button("学习设置"))
        for (text in listOf("不会扫描旧会议", "计费请求", "下场符合条件", "费用请以")) {
            waitFor("$dialog.innerText.includes('$text')")
        }
        report("WEB_SETTINGS scope=1 metering=1 effective=1")
        click("$dialog.querySelector('.sheetClose')")
        val drafts = db.studyBoard().getJSONArray("drafts")
        assertEquals(2, drafts.length())
        val first = drafts.getJSONObject(0)
        val sources = first.getJSONArray("sources")
        assertEquals(2, sources.length())
        for (i in 0..1) {
            openDraft()
            val source = sources.getJSONObject(i)
            val pair = db.speakers(source.getString("doc"))
            val raw = pair.getJSONObject(1)
            assertEquals(raw.getLong("revision"), source.getLong("revision"))
            assertEquals(raw.getLong("n"), source.getLong("n"))
            assertEquals(raw.getString("text"), source.getString("response"))
            click("$dialog.querySelectorAll('article.studyPaper button.studyLink')[$i]")
            waitFor(
                "document.querySelector('.turnReview button[aria-current=true]')?.innerText.includes(" +
                    JSONObject.quote(raw.getString("text")) +
                    ")"
            )
            report(
                "WEB_QUOTE index=$i doc=${source.getString("doc")} version=${source.getLong("version")} turn=${raw.getLong("n")} revision=${raw.getLong("revision")}"
            )
            SystemClock.sleep(950)
            ins.runOnMainSync { web.reload() }
            SystemClock.sleep(750)
            board()
        }
        openDraft()
        click(button("修改说法"))
        click("Array.from($dialog.querySelectorAll('.studyEdit input[type=radio]')).pop()")
        waitFor(
            "$dialog.querySelector('.studyLead h3').innerText===" + JSONObject.quote(phrases.last())
        )
        click(button("保存并确认"), twice = true)
        waitFor("$dialog.innerText.includes('已保存更改')")
        fun confirmed() = db.cards("realm<>''")
        val saved = confirmed().single()
        assertEquals(first.getString("id"), saved.id)
        assertEquals(1L, saved.revision)
        assertEquals(phrases.last(), saved.action)
        assertEquals("user", db.skillOwner(saved))
        report("WEB_EDIT clicks=2 writes=1 id=${saved.id} version=1 owner=user")
        openDraft()
        val stale = drafts.getJSONObject(1)
        val source = stale.getJSONArray("sources").getJSONObject(0)
        val doc = source.getString("doc")
        val rev = source.getLong("revision")
        correct(doc, source.getLong("n"), "OTHER", rev)
        assertEquals(rev + 1, db.speakers(doc).getJSONObject(1).getLong("revision"))
        assertNull(db.skillDraft(stale.getString("id")))
        click(button("确认方法"))
        waitFor("$dialog.innerText.includes('内容已变化') || $dialog.innerText.includes('来源或版本有变化')")
        assertEquals(saved, confirmed().single())
        report("WEB_STALE doc=$doc rev=$rev->${rev+1} staleWrites=0 confirmed=1")
        SystemClock.sleep(1300)
    }

    @Test
    fun reviewUpgradedInstallation() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("upgrade038") == "offline")
        val tc = app.applicationContext as HermesApplication
        check(Build.HARDWARE in listOf("ranchu", "goldfish") && !tc.keys.configured())
        check(Settings.Global.getInt(tc.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        val doc = checkNotNull(tc.getSharedPreferences("qa-038", 0).getString("doc", null))
        check(tc.library.document(doc)?.getString("title") == "QA-038-archive")
        check(!tc.library.hermesStatePresent())
        val temporary = db
        db = tc.library
        try {
            options()
            repeat(2) { createDraft() }
            report("WEB_READY nativeTasks=4 fixedReplies=6")
            SystemClock.sleep(1500)
            val activity =
                ins.startActivitySync(
                    Intent(tc, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            try {
                web =
                    MainActivity::class
                        .java
                        .getDeclaredField("web")
                        .apply { isAccessible = true }
                        .get(activity) as WebView
                review()
            } finally {
                ins.runOnMainSync { activity.finish() }
            }
        } finally {
            db = temporary
            tc.library.setLearningOptions(
                operation(tc.library.learningOptions().revision)
                    .put("keep", false)
                    .put("reflect", false)
                    .put("use", false)
            )
        }
    }
}
