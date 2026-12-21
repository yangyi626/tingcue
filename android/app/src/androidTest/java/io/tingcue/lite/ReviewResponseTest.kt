// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReviewResponseTest {
    @Test
    fun rejectsAmbiguousResponsesBeforeReview() {
        for (body in listOf(
            """{"choices":[],"choices":[]}""",
            """{"choices":[{"message":{},"m\u0065ssage":{}}]}""",
            """{"tool":{"arguments":{"id":1,"id":2}}}""",
            "{}{}", "[]", """{"a":NaN}""",
            """{"a":""" + "[".repeat(40) + "]".repeat(40) + "}",
            "{}" + " ".repeat(65535),
        )) assertTrue(runCatching { checkedReviewResponse(body.toByteArray()) }.isFailure)
        val good = """{"choices":[{"message":true},{"message":false}],"other":null}"""
        assertEquals(2, checkedReviewResponse(good.toByteArray()).getJSONArray("choices").length())
    }
}
