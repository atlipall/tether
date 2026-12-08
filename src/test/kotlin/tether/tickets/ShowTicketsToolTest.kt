package tether.tickets

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

class ShowTicketsToolTest : BasePlatformTestCase() {
    private val store get() = TicketStore.getInstance(project)
    private fun tool(session: String?) = ShowTicketsTool(store, { session })
    private fun shown(id: String, url: Boolean = true) = buildJsonObject {
        put("id", JsonPrimitive(id))
        put("title", JsonPrimitive("Title $id"))
        if (url) put("url", JsonPrimitive("https://linear.app/team/issue/$id/slug"))
        put("status", JsonPrimitive("Todo"))
    }
    private fun args(vararg groups: List<JsonObject>) = buildJsonObject {
        put("tracker", JsonPrimitive("Linear"))
        put("groups", JsonArray(groups.map { buildJsonObject { put("heading", JsonPrimitive("H")); put("tickets", JsonArray(it)) } }))
    }

    override fun setUp() {
        super.setUp()
        store.loadState(TicketStore.State())
        store.deliver = { it() }
    }

    fun testShownTicketsBecomeSeenTicketsOfTheChat() {
        val out = tool("a").call(args(listOf(shown("ENG-1")), listOf(shown("ENG-2", url = false))))
        assertFalse(out.isError)
        assertTrue(out.text, out.text.startsWith("Showed the user 2 tickets as cards"))
        val seen = store.read { it.view("a").seen }
        assertEquals(listOf("linear:ENG-1", "linear:ENG-2"), seen.map { it.key.toString() })
        assertEquals(listOf("Title ENG-1", "Title ENG-2"), seen.map { it.title })
        assertEquals("Todo", seen.first().trackerStatus)
    }

    fun testAShownTicketUpdatesTheRecordATrackerResultMade() {
        store.spot("a", "mcp__linear-server__get_issue", """{"id":"uuid-1","identifier":"ENG-1","title":"Old","url":"https://linear.app/team/issue/ENG-1/slug","status":"Backlog"}""")
        store.track("a", listOf("ENG-1"), TicketStatus.WORKING, null, null, null)
        tool("a").call(args(listOf(shown("ENG-1", url = false))))
        val view = store.read { it.view("a") }
        assertEquals(emptyList<Ticket>(), view.seen)
        assertEquals(TicketKey("linear", "uuid-1"), view.tracked.single().key)
        assertEquals("Todo", view.tracked.single().trackerStatus)
        assertEquals(TicketStatus.WORKING, view.tracked.single().status)
    }

    fun testAddToListTracksTheTicketAsQueuedByTheUser() {
        val ticket = ShownTicket("Linear", "ENG-7", "Seven", "https://linear.app/team/issue/ENG-7/slug", "Todo")
        val changes = mutableListOf<TicketStore.Change>()
        store.subscribe { changes += it }
        store.addShown("a", ticket)
        val added = store.read { it.view("a").tracked.single() }
        assertEquals(TicketStatus.QUEUED, added.status)
        assertEquals(Ticket.USER, added.changedBy)
        assertEquals("Seven", added.title)
        assertEquals(Ticket.USER, changes.last().by)
        assertEquals("I added ENG-7 (Seven) to this chat's tickets. Assign it to me in Linear, and don't start on it until I ask.", ShowTicketsTool.assignRequest(ticket))
    }

    fun testAddToListKeepsAStatusTheTicketAlreadyHas() {
        tool("a").call(args(listOf(shown("ENG-1"))))
        store.track("b", listOf("https://linear.app/team/issue/ENG-1/slug"), TicketStatus.WORKING, null, null, null)
        store.addShown("a", ShownTicket("Linear", "ENG-1", "Title ENG-1"))
        assertEquals(TicketStatus.WORKING, store.read { it.view("a").tracked.single().status })
    }

    fun testARepoNumberWithoutAUrlIsShownButNotStoredOrAdded() {
        val issue = ShownTicket("GitHub", "#4", "Four")
        assertNull(issue.spotted())
        assertFalse(store.addShown("a", issue))
        tool("a").call(buildJsonObject { put("tracker", JsonPrimitive("GitHub")); put("tickets", JsonArray(listOf(shown("#4", url = false)))) })
        assertEquals(emptyList<Ticket>(), store.read { it.view("a").seen })
    }

    fun testShowingTheSameTicketsAgainTellsNoOne() {
        tool("a").call(args(listOf(shown("ENG-1"))))
        val changes = mutableListOf<TicketStore.Change>()
        store.subscribe { changes += it }
        tool("a").call(args(listOf(shown("ENG-1"))))
        assertEquals(emptyList<TicketStore.Change>(), changes)
    }

    fun testNoTicketsOrNoSessionIsAnError() {
        assertTrue(tool("a").call(args(listOf(buildJsonObject { put("id", JsonPrimitive("ENG-1")) }))).isError)
        assertTrue(tool(null).call(args(listOf(shown("ENG-1")))).isError)
    }

    fun testAFlatListAndTrackerNamesAreRead() {
        val flat = buildJsonObject { put("tracker", JsonPrimitive("Jira Cloud")); put("tickets", JsonArray(listOf(shown("PROJ-4", url = false)))) }
        assertEquals(listOf(TicketKey("jira", "PROJ-4")), ShowTicketsTool.shownIn(flat, "Jira Cloud").map { it.spotted()?.key })
        assertEquals(TicketKey("youtrack", "YT-1"), ShownTicket("YouTrack", "YT-1", "One").spotted()?.key)
        assertEquals(TicketKey("jira", "A-1"), ShownTicket("Atlassian", "A-1", "One").spotted()?.key)
    }

    fun testTheSystemPromptNamesTheTool() {
        assertTrue(tether.cli.TetherPrompt.TEXT.contains(ShowTicketsTool.FULL_NAME))
    }
}
