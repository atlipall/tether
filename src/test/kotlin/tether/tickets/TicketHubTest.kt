package tether.tickets

import tether.session.Chat
import tether.session.ChatItem
import tether.session.ChatSpec
import tether.session.Chats
import tether.session.SessionState
import tether.session.SessionView
import tether.session.Activity
import tether.testutil.FakeConnection
import tether.testutil.Fx
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class TicketHubTest : BasePlatformTestCase() {
    private val chats get() = Chats.getInstance(project)
    private val store get() = TicketStore.getInstance(project)
    private val hub get() = TicketHub.getInstance(project)
    private val connections = mutableListOf<FakeConnection>()
    private val views = mutableMapOf<Chat, Recorder>()
    private val root get() = ProjectRootManager.getInstance(project).contentRoots.first().path
    private val task = """{"id":"t1","custom_id":"CU-1","name":"One","url":"https://app.clickup.com/t/t1"}"""

    private class Recorder : SessionView {
        val items = mutableListOf<ChatItem>()
        override fun reset(items: List<ChatItem>) { this.items.clear(); this.items += items }
        override fun item(item: ChatItem) { items += item }
        override fun state(state: SessionState, mode: String?) {}
        override fun insert(text: String) {}
        override fun activity(activity: Activity?) {}
    }

    private fun Chat.items(): List<ChatItem> = views.getValue(this).items

    override fun setUp() {
        super.setUp()
        chats.closeAll()
        store.loadState(TicketStore.State())
        store.deliver = { it() }
        var now = 1000L
        store.clock = { ++now }
        chats.connector = { FakeConnection().also { connections += it } }
        chats.probeConnector = { FakeConnection() }
    }

    override fun tearDown() {
        try { chats.closeAll() } finally { super.tearDown() }
    }

    private fun started(session: String) = chats.open(ChatSpec.inProject(root)).also {
        views[it] = Recorder().also(it::attach)
        it.start()
        connections.last().emit(Fx.init(sessionId = session))
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
    }

    fun testAnotherChatsChangeShowsAsADashedRowAndInTheNextNote() {
        val a = started("sa")
        val b = started("sb")
        store.spot("sa", "mcp__claude_ai_ClickUp__clickup_get_task", task)
        store.spot("sb", "mcp__claude_ai_ClickUp__clickup_get_task", task)
        store.track("sa", listOf("CU-1"), TicketStatus.WORKING, null, null, null)
        assertNull(hub.note(a))
        assertNull(hub.note(b))
        store.track("sb", listOf("CU-1"), TicketStatus.IN_REVIEW, null, "#57", null)
        val row = a.items().filterIsInstance<ChatItem.TicketEvent>().single()
        assertEquals(ChatItem.TicketEvent.Source.OTHER, row.source)
        assertEquals(b.title, row.chat)
        assertTrue(hub.note(a)!!.contains("CU-1: In review in chat '${b.title}' (PR #57)"))
        assertTrue(b.items().filterIsInstance<ChatItem.TicketEvent>().isEmpty())
    }

    fun testTrackTicketsOwnReplyBecomesARow() {
        val a = started("sa")
        hub.toolOutput(a, TrackTicketTool.FULL_NAME, "[Tether] Tracked CU-1 as Working.")
        assertEquals(listOf("CU-1"), a.items().filterIsInstance<ChatItem.TicketEvent>().single().tickets)
    }

    fun testATicketTrackedMidTurnAndSetByTheUserIsInTheNextNote() {
        val a = started("sa")
        store.spot("sa", "mcp__claude_ai_ClickUp__clickup_get_task", task)
        assertNull(hub.note(a))
        store.track("sa", listOf("CU-1"), TicketStatus.WORKING, null, null, null)
        store.setStatus("sa", TicketKey("clickup", "t1"), TicketStatus.BLOCKED)
        assertEquals(TicketEvents.NOTE_HEADER + "\n- CU-1: Blocked, set by the user", hub.note(a))
    }

    fun testTheNoteBaselineFollowsAForkedSession() {
        val a = started("sa")
        store.spot("sa", "mcp__claude_ai_ClickUp__clickup_get_task", task)
        store.track("sa", listOf("CU-1"), TicketStatus.WORKING, null, null, null)
        assertNull(hub.note(a))
        connections.last().emit(Fx.init(sessionId = "sa2"))
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        store.setStatus("sa2", TicketKey("clickup", "t1"), TicketStatus.BLOCKED)
        assertEquals(TicketEvents.NOTE_HEADER + "\n- CU-1: Blocked, set by the user", hub.note(a))
    }
}
