// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/**
 * Synthetic, disconnected. Exercise the same SQLite index and JSON serialization as live speech.
 */
class CrossMeetingTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "cross-${UUID.randomUUID()}.db"
    private var db = Library(ctx, name)
    private val agent = Agent(Credentials(ctx, name))

    @After
    fun close() {
        db.close()
        ctx.deleteDatabase(name)
    }

    private fun restart() {
        db.close()
        db = Library(ctx, name)
    }

    private fun note(project: String, body: String) =
        db.addDocument(UUID.randomUUID().toString(), "周会", "note", listOf(body), project)

    private fun archive(project: String, body: String, language: String = "zh"): String {
        val id = db.start(project, language, scene = "briefing")
        db.roomLine(id, body)
        db.finish(id)
        db.saveArchive(db.pending().single { it.id == id }, "周会", body)
        return id
    }

    private fun revise(id: String, project: String, text: String? = null) =
        db.revise(id, db.document(id)!!.getLong("updated"), project, text != null, text)

    private fun evidence(q: String, project: String, pin: String = "", language: String = "zh") =
        cueEvidence(
            q,
            "briefing",
            project,
            "",
            "",
            db.search(q, project, pin),
            0,
            db.personalContext("briefing", language, project, pin),
        )

    private fun requests(e: Evidence, language: String = "zh") =
        listOf("live", "cue").map { agent.generationBody(it, e.input, language).toString() }

    @Test
    fun repeatedTitlesThirtyDistinctQuestionsAndThreeProjectScopes() {
        val questions =
            listOf(
                "首期优先保什么功能" to "首期优先保离线验票",
                "仓库盘点谁负责" to "仓库盘点交给物流组",
                "新手指引放在哪" to "新手指引放在注册页",
                "运营报表多久刷新" to "运营报表每天刷新",
                "商户入驻先检查什么" to "商户入驻先检查资质",
                "合同复核排在哪一天" to "合同复核定在三月十二日",
                "要给门店发哪些材料" to "给门店发培训手册",
                "测试环境用哪个地区" to "测试环境使用南区",
                "客服入口放在哪里" to "客服入口位于帮助菜单",
                "异常账单怎么处理" to "异常账单转人工复查",
                "交付清单应该包含什么" to "交付清单包含源文件",
                "补货提醒通过什么方式发" to "补货提醒用短信发送",
                "哪个组维护值班表" to "运维组维护值班表",
                "试点门店怎样选" to "试点门店选市区直营店",
                "访谈样本来自哪里" to "访谈样本来自新用户",
                "访客通行需要带什么" to "访客通行要带预约码",
                "外包装要用什么颜色" to "外包装使用浅蓝色",
                "数据校验失败了怎么办" to "数据校验失败时暂停导入",
                "内部培训改到哪天了" to "内部培训改到四月九日",
                "验收标准看哪项指标" to "验收标准看订单成功率",
                "Who owns the pilot rollout?" to "The field team owns the pilot rollout",
                "What format is required for invoices?" to "Invoices must use PDF format",
                "Which browser is supported?" to "The supported browser is Chrome",
                "Where do we host the workshop?" to "We host the workshop in Room C",
                "Which channel handles urgent requests?" to "Urgent requests go to the hotline",
                "How often are backups taken?" to "Backups run nightly",
                "Which carrier ships the packages?" to "The carrier is North Freight",
                "When is design review?" to "Design review is on April 6",
                "Which sample do we demonstrate?" to "Demonstrate the red sample",
                "What is the fallback payment method?" to "The fallback payment method is cash",
            )
        val scopes = listOf("蓝鹭", "蓝鹿", "白鹭")
        val expected =
            questions.mapIndexed { i, (q, fact) ->
                val project = scopes[i % 3]
                val other = scopes[(i + 1) % 3]
                // Exact-question decoys are deliberately better keyword matches than the answer.
                val disabled = note(project, "$q DISABLED")
                revise(disabled, project)
                db.delete(note(project, "$q DELETED"))
                note(other, "$q $fact")
                val id = archive(project, "$fact。", if (i < 20) "zh" else "en")
                if (i % 4 == 0) {
                    revise(id, project, "$q OBSOLETE")
                    revise(id, project, "$fact。")
                }
                id
            }
        restart()
        val misses = mutableListOf<Int>()
        questions.forEachIndexed { i, (q, fact) ->
            val project = scopes[i % 3]
            val lang = if (i < 20) "zh" else "en"
            val result = evidence(q, project, language = lang)
            val hits = result.refs
            assertTrue("scope #$i", hits.size <= 3 && hits.all { it.project == project })
            if (hits.none { it.id == expected[i] && it.text.contains(fact) }) misses.add(i)
            for (body in requests(result, lang)) {
                for (marker in listOf("DISABLED", "DELETED", "OBSOLETE")) assertFalse(
                    "#$i",
                    body.contains(marker),
                )
            }
        }
        assertEquals(30, questions.size)
        assertTrue("missed questions $misses", misses.isEmpty())
    }

    @Test
    fun scopedRequestUsesOnlyApprovedInputsAndForgetsAfterRestart() {
        val project = "蓝鹭"
        val q = "预算减半，先保什么？"
        val pin = note(project, "一期保留离线验票")
        note("蓝鹿", "预算减半先保积分商城")
        val local = PersonalStore(ctx, db, java.io.File(ctx.cacheDir, name))
        fun patch(rev: Int) = obj("opId" to UUID.randomUUID().toString(), "expectedRevision" to rev)
        local.save(
            patch(0)
                .put("fields", obj("nickname" to "LOCAL_ONLY", "role" to "负责试点交付"))
                .put("shared", JSONArray(listOf("role"))),
            false,
        )
        local.save(patch(1).put("feature", "profile").put("enabled", true), true)
        val preference = "先讲结论"
        db.editPreference("", preference, scene = "briefing", lang = "zh")
        restart()
        for (body in requests(evidence(q, project, pin))) {
            for (marker in listOf("离线验票", "负责试点交付", preference)) assertTrue(
                marker,
                body.contains(marker),
            )
            for (marker in listOf("LOCAL_ONLY", "积分商城")) assertFalse(marker, body.contains(marker))
        }
        val conflict = evidence("蓝鹿项目预算减半，先保什么？", project, pin)
        assertTrue(conflict.input.getBoolean("projectUncertain"))
        assertTrue(conflict.sources.isEmpty())
        for (body in requests(conflict)) for (marker in
            listOf("离线验票", "负责试点交付", preference)) assertFalse(body.contains(marker))
        revise(pin, project, "一期保留离线核销")
        for (body in requests(evidence(q, project, pin))) {
            assertFalse(body.contains("离线验票"))
            assertTrue(body.contains("离线核销"))
        }
        db.delete(pin)
        db.editPreference(preference, "")
        restart()
        for (body in requests(evidence(q, project, pin))) {
            for (marker in listOf("离线验票", "离线核销", preference, "积分商城")) assertFalse(
                body.contains(marker)
            )
        }
    }
}
