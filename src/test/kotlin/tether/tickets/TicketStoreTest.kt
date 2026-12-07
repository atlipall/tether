package tether.tickets

import com.intellij.testFramework.fixtures.BasePlatformTestCase

class TicketStoreTest : BasePlatformTestCase() {
    private val store get() = TicketStore.getInstance(project)
    private val changes = mutableListOf<TicketStore.Change>()
    private lateinit var unsubscribe: () -> Unit

    override fun setUp() {
        super.setUp()
        store.loadState(TicketStore.State())
        store.deliver = { it() }
        store.clock = { 42 }
        unsubscribe = store.subscribe { changes += it }
    }

    override fun tearDown() {
        try { unsubscribe() } finally { super.tearDown() }
    }

    private val task = """{"id":"t1","custom_id":"CU-1","name":"One","url":"https://app.clickup.com/t/t1","status":"to do"}"""

    fun testSpottingNotifiesWithNoAuthor() {
        store.spot("a", "mcp__claude_ai_ClickUp__clickup_get_task", task)
        assertEquals(TicketStore.Change(setOf(TicketKey("clickup", "t1")), null), changes.single())
    }

    fun testTetherToolsAndUnreadableResultsAreIgnored() {
        store.spot("a", "mcp__tether__diagnostics", task)
        store.spot("a", "mcp__claude_ai_ClickUp__clickup_get_task", "Done.")
        assertTrue(changes.isEmpty())
    }

    fun testTrackingNotifiesWithTheSession() {
        store.spot("a", "mcp__claude_ai_ClickUp__clickup_get_task", task)
        store.track("a", listOf("CU-1"), TicketStatus.WORKING, null, null, null)
        assertEquals("a", changes.last().by)
        assertEquals(42L, store.read { it.ticket(TicketKey("clickup", "t1"))!!.changedAt })
    }

    fun testStateSurvivesSaveAndLoad() {
        store.spot("a", "mcp__claude_ai_ClickUp__clickup_get_task", task)
        val saved = store.state
        store.loadState(TicketStore.State())
        store.loadState(saved)
        assertEquals(1, store.read { it.view("a").seen.size })
    }

    fun testBadStateLoadsEmpty() {
        store.loadState(TicketStore.State().apply { json = "{" })
        assertTrue(store.read { it.view("a").seen.isEmpty() })
    }

    fun testAThrowingListenerDoesNotStopTheOthers() {
        val later = mutableListOf<TicketStore.Change>()
        val stopThrowing = store.subscribe { throw IllegalStateException("disposed browser") }
        val stopLater = store.subscribe { later += it }
        try {
            store.spot("a", "mcp__claude_ai_ClickUp__clickup_get_task", task)
            assertEquals(1, later.size)
        } finally {
            stopThrowing()
            stopLater()
        }
    }
}
