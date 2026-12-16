package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.time.LocalDate
import java.util.UUID
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class TaskExtractionTest {
    private val text = "明天发报价，之前先核价。"
    private val input = TaskExtraction.input(text, LocalDate.parse("2027-01-01"))
    private val reply =
        """{"tasks":[{"title":"核价","quote":"先核价","due":"2027-01-01","deadline":""},{"title":"发报价","quote":"明天发报价","due":"2027-01-02","deadline":"明天"},{"title":"核价","quote":"核价"}]}"""

    @Test
    fun modelCannotBorrowAnAdjacentDeadlineOrPickOneOfTwoDates() {
        fun due(source: String, quote: String, deadline: String): String {
            val raw =
                obj(
                    "tasks" to
                        JSONArray()
                            .put(
                                obj(
                                    "title" to "发报价",
                                    "quote" to quote,
                                    "deadline" to deadline,
                                    "due" to "2030-01-31",
                                )
                            )
                )
            return TaskExtraction.parse(
                    raw.toString(),
                    TaskExtraction.input(source, LocalDate.parse("2027-01-01")),
                )
                .getJSONObject(0)
                .getString("due")
        }
        assertEquals("", due("明天去仓库，发报价。", "发报价", "明天"))
        assertEquals("", due("今天或明天发报价。", "发报价", "明天"))
        assertEquals("2027-01-01", due("今天发报价，明天再核对。", "发报价", "明天"))
        assertEquals("2027-01-02", due("今天去仓库，明天发报价。", "明天发报价", "明天"))
        assertEquals("2027-01-02", due("2027-01-02发报价。", "发报价", "2027-01-02"))
    }

    @Test
    fun repeatedSaveDoesNotDuplicateOrReorderOpenTasks() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "repeat-" + UUID.randomUUID() + ".db"
        var db = Library(ctx, name)
        try {
            val items = TaskExtraction.parse(reply, input)
            val saved = db.addTasks(items)
            val order = (1 downTo 0).map { saved.getJSONObject(it).getString("id") }
            db.orderTasks(JSONArray(order))
            db.close()
            db = Library(ctx, name)
            val again = db.addTasks(items)
            assertEquals(order, List(again.length()) { again.getJSONObject(it).getString("id") })
            items.getJSONObject(0).put("due", "2027-02-01")
            assertEquals(3, db.addTasks(items).length())
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun validatesSourcesAndDatesWithoutLosingOrder() {
        assertEquals(
            "FRIDAY",
            TaskExtraction.input(text, LocalDate.parse("2027-01-01")).getString("weekday"),
        )
        val tasks = TaskExtraction.parse(reply, input)
        assertEquals(2, tasks.length())
        assertEquals("核价", tasks.getJSONObject(0).getString("title"))
        assertEquals("", tasks.getJSONObject(0).getString("due"))
        assertEquals("2027-01-02", tasks.getJSONObject(1).getString("due"))
        assertEquals(
            "",
            TaskExtraction.parse(
                    reply.replace("2027-01-02", "2027-02-30").replace("明天", "本月"),
                    TaskExtraction.input("本月发报价，之前先核价。", LocalDate.now()),
                )
                .getJSONObject(1)
                .getString("due"),
        )
        assertEquals(0, TaskExtraction.parse("""{"tasks":[]}""", input).length())
        assertTrue(
            runCatching {
                    TaskExtraction.parse(reply, TaskExtraction.input("另外一句话", LocalDate.now()))
                }
                .isFailure
        )
        assertTrue(runCatching { TaskExtraction.parse("""{"overflow":true}""", input) }.isFailure)
        assertTrue(runCatching { TaskExtraction.parse(reply.dropLast(6), input) }.isFailure)
    }

    @Test
    fun recoverOnlyDirectDates() {
        val raw = """{"tasks":[{"title":"发报价","quote":"发报价","due":"","deadline":""}]}"""
        fun date(source: String) =
            TaskExtraction.parse(raw, TaskExtraction.input(source, LocalDate.parse("2026-12-31")))
                .getJSONObject(0)
                .getString("due")
        assertEquals("2026-12-31", date("今天发报价，之前先核价。"))
        assertEquals("2027-01-01", date("明天发报价"))
        assertEquals("", date("今天或明天发报价"))
        assertEquals("", date("今天先核价，发报价"))
        assertEquals("", date("今天发报价，明天发报价"))
    }

    @Test
    fun batchOrderSurvivesEditsAndReopen() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "planner-" + UUID.randomUUID() + ".db"
        var db = Library(ctx, name)
        try {
            val old = db.changeTask(obj("title" to "旧任务", "status" to "open")).getJSONObject(0)
            val items = TaskExtraction.parse(reply, input)
            val invalid = JSONArray(items.toString())
            invalid.getJSONObject(1).put("due", "2026-02-30")
            assertTrue(runCatching { db.addTasks(invalid) }.isFailure)
            assertEquals(1, db.tasks().length())
            items.getJSONObject(0).put("id", old.getString("id")).put("status", "delete")
            val saved = db.addTasks(items)
            fun titles(rows: JSONArray) =
                List(rows.length()) { rows.getJSONObject(it).getString("title") }
            assertEquals(listOf("核价", "发报价", "旧任务"), titles(saved))
            val ids = (0..2).map { saved.getJSONObject(it).getString("id") }
            assertTrue(
                runCatching { db.orderTasks(JSONArray(listOf(ids[0], ids[0], ids[2]))) }.isFailure
            )
            db.orderTasks(JSONArray(listOf(ids[1], ids[2], ids[0])))
            db.changeTask(old.put("title", "改过的任务"))
            db.close()
            db = Library(ctx, name)
            assertEquals(listOf("发报价", "改过的任务", "核价"), titles(db.tasks()))
            db.changeTask(old.put("status", "done"))
            assertTrue(runCatching { db.orderTasks(JSONArray(ids)) }.isFailure)
            db.orderTasks(JSONArray(listOf(ids[0], ids[1])))
            assertEquals(
                listOf("核价", "改过的任务", "发报价"),
                titles(db.changeTask(old.put("status", "open"))),
            )
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    @Test
    fun realSuggestedOrderWhenKeyProvided() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val file = java.io.File(ctx.cacheDir, "qa-task-key")
        org.junit.Assume.assumeTrue(file.isFile)
        val keys = Credentials(ctx, "qa-tasks")
        try {
            keys.save(file.readText().trim())
            file.delete()
            val agent = Agent(keys)
            fun extract(source: String, lang: String): JSONArray {
                val input = TaskExtraction.input(source, LocalDate.parse("2026-12-15"))
                return TaskExtraction.parse(agent.generate("extractTasks", input, lang), input)
            }
            val ordered = extract("今天把报价发给客户，发之前先和财务核对折扣。明天再整理会议纪要。", "zh")
            assertEquals(3, ordered.length())
            assertTrue(ordered.getJSONObject(0).getString("title").contains("折扣"))
            assertEquals("2026-12-15", ordered.getJSONObject(1).getString("due"))
            assertEquals("2026-12-16", ordered.getJSONObject(2).getString("due"))
            val remaining =
                extract(
                    "The contract is already signed. The review was cancelled. No follow-up required.",
                    "en",
                )
            assertEquals(0, remaining.length())
        } finally {
            file.delete()
            keys.save("")
        }
    }
}
