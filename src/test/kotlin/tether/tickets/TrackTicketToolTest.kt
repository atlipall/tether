package tether.tickets

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

class TrackTicketToolTest : BasePlatformTestCase() {
    private val store get() = TicketStore.getInstance(project)
    private fun tool(session: String?) = TrackTicketTool(store, { session }, { if (it == "b") "Review fixes" else null })
    private val task = """{"id":"t1","custom_id":"CU-1","name":"One","url":"https://app.clickup.com/t/t1"}"""

    override fun setUp() {
        super.setUp()
        store.loadState(TicketStore.State())
        store.deliver = { it() }
    }

    fun testTracksASeenTicketAndNamesOtherChats() {
        store.spot("a", "mcp__claude_ai_ClickUp__clickup_get_task", task)
        store.spot("b", "mcp__claude_ai_ClickUp__clickup_get_task", task)
        store.track("b", listOf("CU-1"), TicketStatus.WORKING, null, null, null)
        val out = tool("a").call(buildJsonObject { put("ticket", JsonPrimitive("CU-1")); put("status", JsonPrimitive("In review")); put("pr", JsonPrimitive("#57")) })
        assertFalse(out.isError)
        assertEquals("[Tether] Tracked CU-1 as In review (PR #57).\nAlso in 'Review fixes', In review.", out.text)
    }

    fun testAnArrayOfSubticketsIsQueuedTogether() {
        val subs = (1..3).joinToString(",") { """{"id":"s$it","custom_id":"CU-5$it","name":"S$it","url":"https://app.clickup.com/t/s$it","parent":"p"}""" }
        store.spot("a", "mcp__claude_ai_ClickUp__clickup_filter_tasks", """{"tasks":[$subs]}""")
        store.spot("a", "mcp__claude_ai_ClickUp__clickup_get_task", """{"id":"p","custom_id":"CU-400","name":"P","url":"https://app.clickup.com/t/p"}""")
        val out = tool("a").call(buildJsonObject { put("ticket", JsonArray((1..3).map { JsonPrimitive("CU-5$it") })); put("status", JsonPrimitive("Queued")) })
        assertEquals("[Tether] Tracked CU-51, CU-52, CU-53 as Queued (subtickets of CU-400).", out.text)
    }

    fun testATicketCanBeGivenWithItsTitle() {
        val issue = { n: Int -> buildJsonObject { put("ticket", JsonPrimitive("https://github.com/a/b/issues/$n")); put("title", JsonPrimitive("Issue $n")) } }
        val out = tool("a").call(buildJsonObject { put("ticket", JsonArray(listOf(issue(5), JsonPrimitive("https://github.com/a/b/issues/6")))); put("status", JsonPrimitive("Queued")) })
        assertFalse(out.isError)
        val titles = store.read { book -> book.view("a").tracked.map { it.displayId to it.title } }
        assertEquals(listOf("#5" to "Issue 5", "#6" to null), titles)
    }

    fun testTheAgentAHandedTicketGoesToIsKept() {
        store.spot("a", "mcp__claude_ai_ClickUp__clickup_get_task", task)
        tool("a").call(buildJsonObject { put("ticket", JsonPrimitive("CU-1")); put("status", JsonPrimitive("Working")); put("agent", JsonPrimitive("Build the form")) })
        assertEquals(listOf(AgentLink("a", "Build the form")), store.read { it.view("a").tracked.single().agents })
    }

    fun testUnknownWithoutAUrlIsAnError() {
        val out = tool("a").call(buildJsonObject { put("ticket", JsonPrimitive("CU-999")); put("status", JsonPrimitive("Working")) })
        assertTrue(out.isError)
        assertEquals("Tether doesn't know CU-999 yet. Pass the ticket's url, or fetch it with the tracker's tools first.", out.text)
    }

    fun testABadStatusOrNoSessionIsAnError() {
        assertTrue(tool("a").call(buildJsonObject { put("ticket", JsonPrimitive("CU-1")); put("status", JsonPrimitive("Shipped")) }).isError)
        assertTrue(tool(null).call(buildJsonObject { put("ticket", JsonPrimitive("CU-1")); put("status", JsonPrimitive("Working")) }).isError)
    }

    fun testTheSystemPromptNamesTheTool() {
        assertTrue(tether.cli.TetherPrompt.TEXT.contains(TrackTicketTool.FULL_NAME))
    }
}
