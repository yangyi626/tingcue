// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal class DeliveryShadowTest : SnapshotFixture() {
    private fun probe(shadow: DeliveryShadow, question: String = "回滚条件谁确认？"): JSONObject {
        val metrics = TurnMetrics(0)
        shadow.observe(question, metrics)
        return metrics.appendTo(obj("timings" to JSONObject()))
    }

    @Test
    fun localMatchHasNoContentAndCannotSurviveRevocation() {
        permit()
        seed()
        val fence = ContextFence()
        val epoch = fence.version
        val live = { fence.current(epoch) && !fence.blocked }
        assertNull(DeliveryShadow.prepare(db, scope, live))
        db.reviewDelivery(edit("confirm").put("method", "私有测试方法"), 3)
        assertNull(DeliveryShadow.prepare(db, scope.copy(project = "other"), live))
        assertNull(DeliveryShadow.prepare(db, scope.copy(scene = "speech"), live))
        val shadow = DeliveryShadow.prepare(db, scope, live)!!
        val row = probe(shadow)
        assertTrue(row.getBoolean("deliveryShadowMatch"))
        assertFalse(row.toString().contains("私有测试方法"))
        assertFalse(row.toString().contains(active().single().id))
        assertFalse(probe(shadow, "已经确认回滚。").has("deliveryShadowMatch"))
        assertFalse(probe(shadow, "回滚和供应商谁跟？").has("deliveryShadowMatch"))
        fence.begin()
        fence.finish(null, true)
        assertFalse(probe(shadow).has("deliveryShadowMatch"))
        assertNull(DeliveryShadow.prepare(db, scope, live))
    }

    @Test
    fun revisionAndCustomLimitsCannotBeAssumedApplicable() {
        snapshot()
        val shadow = DeliveryShadow.prepare(db, scope) { true }!!
        db.reviewDelivery(edit("edit").put("boundary", "仅周一评审使用"), 3)
        assertFalse(probe(shadow).has("deliveryShadowMatch"))
        val edited = DeliveryShadow.prepare(db, scope) { true }!!
        assertFalse(probe(edited).has("deliveryShadowMatch"))
    }
}
