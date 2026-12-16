// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.io.EOFException
import java.util.UUID
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class ReplyIntegrityTest {
    @Test
    fun punctuationDoesNotMakeABrokenCueComplete() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val credentials = Credentials(ctx, UUID.randomUUID().toString())
        val fake =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val event =
                        """{"choices":[{"delta":{"content":"今天发货。"},"finish_reason":"length"}]}"""
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("ok")
                        .body("data: $event\n\ndata: [DONE]\n\n".toResponseBody())
                        .build()
                }
                .build()
        try {
            credentials.save("offline-placeholder")
            assertThrows(EOFException::class.java) {
                Agent(credentials, fake).generate("cue", obj("question" to "什么时候发货？"), "zh")
            }
        } finally {
            credentials.erase()
        }
    }

    @Test
    fun noReuseAcrossAmountsUnitsCalendarOrConditionalScope() {
        val quote = "周三培训，预算8万元。"
        val ref = Source("fixture", "培训", quote, 1, 0)
        val lines = listOf(PreparedVoice.Line("培训怎么安排？", quote, quote, ref))
        val unexpected =
            listOf("周四培训怎么安排？", "下周三培训怎么安排？", "8万人怎么安排？", "8元怎么安排？", "预算8万美元怎么安排？", "如果培训暂缓怎么安排？")
                .filter { PreparedVoice.offer(obj("question" to it), lines).isNotEmpty() }
        assertTrue(unexpected.toString(), unexpected.isEmpty())
        assertEquals(lines, PreparedVoice.offer(obj("question" to "周三培训怎么安排？"), lines))
    }
}
