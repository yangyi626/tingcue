// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test

/** Offline matching/transport tests. Native file and database tests are in NativeLiveSkillTest. */
internal open class LiveSkillsFixture {
    val inline = Executor { it.run() }
    val scope = DeliveryScope("云舟", "discussion", "zh")
    val epoch = AtomicLong()
    val question = "这次能按期交付吗？"
    val hit =
        MethodHit(
            "privateTestId",
            3,
            4,
            5,
            DeliveryCheck.DEPENDENCY,
            "外部依赖能按时就绪吗？",
            deliveryBoundary("zh"),
            MethodSource("privateSource", 1, 1, 2),
            0,
        )

    fun session(
        hits: List<MethodHit> = listOf(hit),
        apply: Boolean = true,
        lang: String = "zh",
        permitted: () -> Boolean = { true },
    ) =
        LiveSkills().apply {
            prepare(inline) {
                LiveSkillBook(scope.copy(lang = lang), apply, hits, epoch, epoch.get(), permitted)
            }
        }

    fun data(q: String = question, prior: String = "", refs: List<Source> = emptyList()) =
        cueEvidence(q, scope.scene, scope.project, prior, "", refs, 0, PersonalContext()).input

    fun metrics() = TurnMetrics(SystemClock.elapsedRealtime())

    fun send(label: String, line: String) =
        InstrumentationRegistry.getInstrumentation()
            .sendStatus(2, Bundle().apply { putString("stream", "$label $line") })
}

internal class LiveSkillsTest : LiveSkillsFixture() {
    @Test
    fun signedOffOrReadyMustNotBeAskedAgain() {
        for (statement in listOf("外部依赖已到位。", "外部依赖都搞定了。", "所有外部依赖均已落实。", "外部依赖已经解决。")) {
            assertNull(statement, session().choose(data(question, statement), metrics(), true))
        }
        val english = hit.copy(method = hit.goal.question("en"), boundary = deliveryBoundary("en"))
        assertNull(
            session(listOf(english), lang = "en")
                .choose(
                    data("Can we deliver on time?", "The vendor has signed off."),
                    metrics(),
                    true,
                )
        )
    }

    @Test
    fun openVsAssignedResolvedNegativeAmbiguousOrConflicting() {
        val one = session()
        for (q in
            listOf(
                "这周能上线吗？",
                "明天可以如期发布吗？",
                "云舟项目，怎么评估上线风险？",
                "我们能按时交付吗",
                "发布前要怎么确认外部依赖？",
            )) assertEquals(q, hit, one.choose(data(q), metrics(), true)?.hit)
        val en = hit.copy(method = hit.goal.question("en"), boundary = deliveryBoundary("en"))
        val english = session(listOf(en), lang = "en")
        assertEquals(en, english.choose(data("Can we deliver on time?"), metrics(), true)?.hit)
        assertNull(
            english.choose(data("Can we deliver on time?", "Already confirmed"), metrics(), true)
        )
        for (q in
            listOf(
                "小陈来回答，这周能上线吗？",
                "这个问题小王先说",
                "这周能上线吗？没问题。",
                "我自己来答",
                "刚刚的话撤回",
                "隔壁桌问能否上线？",
                "不用管外部依赖，能上线吗？",
                "提问示例：如何上线？",
                "这周能上线吗？好的",
                "云帆项目，怎么评估上线风险？",
                "能上线吗，不用回答。",
                "Can we ship? Yes.",
                "交付前检查回滚方案吗？",
            )) assertNull(q, one.choose(data(q), metrics(), true))
        for (prior in
            listOf(
                "外部依赖已确认。",
                "接口已通过验收。",
                "这周不影响交付",
                "外部依赖没有了",
                "小王先回答。",
                "问题留给供应商来答。",
                "先听我说完",
                "我来读一个示例",
                "上次已经决定下周发布",
                "周五交付。",
            )) {
            val input = data(prior = prior)
            TurnRouting.attach(input, prior)
            assertNull(prior, one.choose(input, metrics(), true))
        }
        for (ref in
            listOf(
                Source("x", "记录", "已完成验收。", 1, 0, "云舟"),
                Source("y", "记录", "评估方案", 1, 0, "别的项目"),
            )) assertNull(one.choose(data(refs = listOf(ref)), metrics(), true))
        for (d in
            listOf(
                data().put("leadIn", "请小陈补充"),
                data().put("voiceHint", "similar_to_recent_background_voice"),
                data().put("projectUncertain", true),
                data().put("prepared", jsonList(listOf("x"))),
                data().put("preferences", jsonList(listOf("不要追问外部依赖。"))),
            )) assertNull(one.choose(d, metrics(), true))
        assertNull(one.choose(data(), metrics(), false))
        assertNull(session(listOf(hit.copy(expires = 1))).choose(data(), metrics(), true))
        val second =
            hit.copy(
                id = "other",
                goal = DeliveryCheck.ROLLBACK,
                method = DeliveryCheck.ROLLBACK.question("zh"),
            )
        val two = session(listOf(hit, second))
        assertNull(two.choose(data(), metrics(), true))
        assertEquals(second, two.choose(data("上线前怎么检查回滚方案？"), metrics(), true)?.hit)
        assertNull(session(emptyList()).choose(data(), metrics(), true))
    }

    @Test
    fun noWaitForUnavailableSnapshotOrFaultAndNoLateActivation() {
        var pending: Runnable? = null
        val waiting = LiveSkills()
        waiting.prepare(Executor { pending = it }) {
            LiveSkillBook(scope, true, listOf(hit), epoch, 0) { true }
        }
        val m = metrics()
        assertNull(waiting.choose(data(), m, true))
        assertTrue(m.appendTo(obj("timings" to obj())).toString().contains("NOT_READY"))
        waiting.close()
        pending!!.run()
        assertNull(waiting.choose(data(), metrics(), true))
        val unavailable = LiveSkills()
        unavailable.prepare(inline) { error("unavailable") }
        assertNull(unavailable.choose(data(), metrics(), true))
        val now = AtomicLong()
        val late = LiveSkills { now.addAndGet(150_000_001L) }
        late.prepare(inline) { LiveSkillBook(scope, true, listOf(hit), epoch, 0) { true } }
        val trace = metrics()
        assertNull(late.choose(data(), trace, true))
        assertTrue(trace.appendTo(obj("timings" to obj())).toString().contains("TIMEOUT"))
        assertNull(session().choose(data(), metrics(), true, 0))
    }

    @Test
    fun revocationAtMatchOrInFlightCancelsNoNewGeneration() {
        val before = session().choose(data(), metrics(), true)!!
        epoch.incrementAndGet()
        val old = data()
        assertFalse(before.attach(old))
        assertFalse(old.has("possibleWording"))
        val fence = ContextFence()
        val active = session { fence.current(0) }
        val choice = active.choose(data(), metrics(), true)!!
        var calls = 0
        withAnswerStream(
            listOf("REPLY|[M]", "REPLY|先问清验收条件。"),
            {
                if (calls++ == 0) {
                    fence.begin()
                    active.close()
                    fence.finish("method", true)
                }
            },
        ) { agent ->
            val result = fence.decide(0, agent, data(), "zh", metrics(), emptyList(), choice)!!
            assertEquals(TurnAction.PARTIAL, result.action)
            assertFalse(choice.current())
            assertFalse(choice.mayArchive())
            assertNull(active.choose(data(), metrics(), true))
            assertEquals(
                "先问清验收条件。",
                fence.decide(fence.version, agent, data(), "zh", metrics(), emptyList())!!.sentence,
            )
        }
        assertEquals(2, calls)
    }

    @Test
    fun questionIsNotEvidenceOrPermissionAndTraceIsAnonymous() {
        val log = metrics()
        val input = data()
        val option = session().choose(input, log, true)!!
        assertTrue(option.attach(input))
        for (claim in
            listOf(
                "一定可以上线。",
                "我们保证本周发布。",
                "依赖已解决，可以交付。",
                "周二上线。",
                "We can ship tomorrow.",
                "外部接口已经完成。",
            )) assertFalse(claim, CueEvidence.supported(claim, input))
        for (raw in listOf("NOTE", "BACKGROUND", "DROP", "PASS")) assertNotEquals(
            TurnAction.REPLY,
            LiveDecision.parse(raw, question, method = hit.method)!!.action,
        )
        assertNull(LiveDecision.parse("REPLY|[M]", question))
        assertEquals(hit.method, CueEvidence.review(hit.method, input, "zh", log, true))
        option.checked(hit.method)
        val row = log.appendTo(obj("timings" to obj())).toString()
        for (text in
            listOf(hit.id, hit.source.doc, hit.method, scope.project, question)) assertFalse(
            row.contains(text)
        )
        assertTrue(row.contains("CHECKED"))
        assertFalse(row.contains("PLAYED"))
    }
}
