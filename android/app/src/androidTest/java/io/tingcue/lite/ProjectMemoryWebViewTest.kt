// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Run with -e projectMemory fresh on an empty disposable offline emulator only. */
class ProjectMemoryWebViewTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private lateinit var web: WebView
    private val dialog = "Array.from(document.querySelectorAll('dialog[open]')).pop()"
    private val card = "document.querySelector('.projectMemory .knowledgeReview')"
    private val quote = "试点预算为120.50万元。"
    private val doc = "qa-memory-budget"

    private fun js(expr: String): String {
        val ready = CountDownLatch(1)
        var result = ""
        ins.runOnMainSync {
            web.evaluateJavascript(expr) {
                result = it
                ready.countDown()
            }
        }
        check(ready.await(5, TimeUnit.SECONDS))
        return result
    }

    private fun await(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) {
                "Missing $label in " + js("document.body.innerText.slice(-600)")
            }
            SystemClock.sleep(100)
        }
    }

    private fun expect(expr: String) = await(expr) { js("!!($expr)") == "true" }

    private fun click(selector: String) {
        expect("($selector) && !($selector).disabled")
        assertEquals(
            "true",
            js(
                "(()=>{const el=$selector;el.scrollIntoView({block:'center'});if(el.disabled)return false;el.click();return true})()"
            ),
        )
    }

    private fun button(label: String, root: String = dialog) {
        val text = JSONObject.quote(label)
        click(
            "Array.from($root.querySelectorAll('button')).find(b=>b.innerText.trim()===$text||b.getAttribute('aria-label')===$text)"
        )
    }

    private fun chooseSource() {
        button("资料授权")
        click("$dialog.querySelector('button[role=radio][aria-label=预算原文]')")
    }

    private fun createProject() {
        button("知识库", "document.querySelector('nav')")
        button("项目记忆", "document")
        button("开启项目记忆")
        click("$dialog.querySelector('details summary')")
        // Use the platform setter so the normal React onChange path receives this field.
        assertEquals(
            "true",
            js(
                """(()=>{
                    const input=$dialog.querySelector('input[type=text]');
                    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(input,'星河');
                    return input.dispatchEvent(new Event('input',{bubbles:true}));
                })()"""
            ),
        )
        button("新建项目")
        expect("$dialog.querySelector('button[aria-label=当前项目]')?.innerText.includes('星河')")
    }

    private fun readOriginal() {
        button("查看依据", card)
        val automation = ins.uiAutomation
        await("native citation and OK") {
            val root = automation.rootInActiveWindow ?: return@await false
            if (root.packageName?.toString() != ins.targetContext.packageName) return@await false
            if (
                root.findAccessibilityNodeInfosByText(quote).none {
                    it.text?.contains(quote) == true
                }
            )
                return@await false
            val ok =
                root.findAccessibilityNodeInfosByText("确定").firstOrNull {
                    it.isClickable && it.isEnabled && it.text?.toString() == "确定"
                } ?: return@await false
            ok.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    @Test
    fun authorizeInspectConfirmAndWithdraw() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("projectMemory") == "fresh")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val tc = ins.targetContext.applicationContext as TingCue
        check(Settings.Global.getInt(tc.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        check(!tc.keys.configured() && tc.settings.getString("ui", "zh") == "zh")
        val db = tc.library
        fun count(sql: String) = synchronized(db) { db.rows(sql) { it.getLong(0) }.single() }
        check(count("SELECT count(*) FROM docs") == 0L)
        check(count("SELECT count(*) FROM mc_project WHERE ungrouped=0") == 0L)
        check(count("SELECT enabled FROM mc_profile") == 0L)
        db.addDocument(doc, "预算原文", "file", listOf("说明。", "🔭记录。$quote"))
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
            createProject()
            chooseSource()
            button("授权并提炼")
            expect("$dialog.innerText.includes('预算原文 → 星河')")
            assertEquals(0L, count("SELECT count(*) FROM mc_grant"))
            button("确认授权")
            expect("$card?.innerText.includes('120.50 万元')")
            assertEquals(1L, count("SELECT count(*) FROM mc_grant WHERE doc='$doc'"))
            assertEquals(1L, count("SELECT count(*) FROM mc_fact WHERE head=1 AND status='DRAFT'"))
            assertEquals(
                1L,
                count(
                    "SELECT count(*) FROM mc_proof WHERE doc='$doc' AND page=2 AND offset=5 AND length=${quote.length}"
                ),
            )
            readOriginal()
            button("确认", card)
            expect("$card?.innerText.includes('已生效')")
            assertEquals(
                1L,
                count(
                    "SELECT count(*) FROM mc_fact WHERE head=1 AND status='ACTIVE' AND revision=2"
                ),
            )
            click("$dialog.querySelector('.memoryHeading button')")
            expect("$card?.innerText.includes('已生效')")
            chooseSource()
            button("撤销来源授权")
            button("确认撤销")
            expect("$dialog.querySelector('.memoryHeading') && !$card")
            assertEquals(0L, count("SELECT count(*) FROM mc_grant"))
            assertEquals(1L, count("SELECT count(*) FROM mc_source WHERE doc='$doc' AND blocked=2"))
            assertEquals(1L, count("SELECT count(*) FROM docs WHERE id='$doc'"))
            button("关闭项目记忆")
            expect("$dialog.innerText.includes('开启项目记忆')")
            assertEquals(0L, count("SELECT enabled FROM mc_profile"))
        } finally {
            ins.runOnMainSync { activity.finish() }
        }
    }
}
