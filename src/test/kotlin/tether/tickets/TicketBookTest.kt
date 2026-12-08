package tether.tickets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TicketBookTest {
    private val book = TicketBook()
    private fun spotted(id: String, parent: String? = null, url: String? = "https://app.clickup.com/t/$id", display: String = id.uppercase()) =
        Spotted(TicketKey("clickup", id), "Title $id", url, display, "to do", parent?.let { TicketKey("clickup", it) })
    private fun result(vararg s: Spotted, seen: Boolean = true) = TicketSpotter.Result(s.toList(), if (seen) s.mapTo(LinkedHashSet()) { it.key } else emptySet())
    private fun key(id: String) = TicketKey("clickup", id)

    @Test fun aSpottedTicketIsSeenInThatChatOnly() {
        book.spotted("a", result(spotted("t1")))
        assertEquals(listOf(key("t1")), book.view("a").seen.map { it.key })
        assertTrue(book.view("b").seen.isEmpty())
    }

    @Test fun trackingMovesASeenTicketToTrackedAndMakesItCurrentWhenWorking() {
        book.spotted("a", result(spotted("t1")))
        val out = book.track("a", listOf("T1"), TicketStatus.WORKING, "writing tests", null, null, now = 5)
        assertEquals(TicketStatus.WORKING, out.tickets.single().status)
        val view = book.view("a")
        assertEquals(listOf(key("t1")), view.tracked.map { it.key })
        assertTrue(view.seen.isEmpty())
        assertEquals(key("t1"), view.current)
        assertEquals("a", book.ticket(key("t1"))!!.changedBy)
    }

    @Test fun lookupOrderIsKeyThenUrlThenDisplayIdThenRawId() {
        book.spotted("a", result(spotted("t1", display = "CU-1")))
        assertEquals(key("t1"), book.find("a", "clickup:t1")!!.key)
        assertEquals(key("t1"), book.find("a", "https://app.clickup.com/t/t1")!!.key)
        assertEquals(key("t1"), book.find("a", "cu-1")!!.key)
        assertEquals(key("t1"), book.find("a", "t1")!!.key)
        assertNull(book.find("a", "CU-999"))
    }

    @Test fun anotherChatFindsATicketThroughTheWholeStore() {
        book.spotted("a", result(spotted("t1", display = "CU-1")))
        assertEquals(key("t1"), book.find("b", "CU-1")!!.key)
    }

    @Test fun anUnknownUrlMakesABareRecordThatALaterResultFillsIn() {
        val out = book.track("a", listOf("https://linear.app/acme/issue/ENG-1/x"), TicketStatus.WORKING, null, null, null, 1)
        assertNull(out.tickets.single().title)
        book.spotted("a", result(Spotted(TicketKey("linear", "uuid-1"), "Real title", "https://linear.app/acme/issue/ENG-1/x", "ENG-1", "Todo", null)))
        val view = book.view("a")
        assertEquals(listOf(TicketKey("linear", "uuid-1")), view.tracked.map { it.key })
        assertEquals("Real title", view.tracked.single().title)
        assertEquals(TicketStatus.WORKING, view.tracked.single().status)
        assertEquals(TicketKey("linear", "uuid-1"), view.current)
    }

    @Test fun aKnownTicketIsTrackedByAUrlWithAnotherSlug() {
        book.spotted("a", result(Spotted(TicketKey("linear", "uuid-1"), "Real title", "https://linear.app/acme/issue/ENG-1/x", "ENG-1", "Todo", null)))
        val out = book.track("a", listOf("https://linear.app/acme/issue/ENG-1"), TicketStatus.WORKING, null, null, null, 1)
        assertEquals(TicketKey("linear", "uuid-1"), out.tickets.single().key)
        val view = book.view("a")
        assertEquals(listOf(TicketKey("linear", "uuid-1")), view.tracked.map { it.key })
        assertEquals("Real title", view.tracked.single().title)
        assertTrue(view.seen.isEmpty())
    }

    @Test fun aBareRecordAlsoMatchesByDisplayId() {
        book.track("a", listOf("https://linear.app/acme/issue/ENG-2/slug"), TicketStatus.QUEUED, null, null, null, 1)
        book.spotted("a", result(Spotted(TicketKey("linear", "uuid-2"), "T", "https://linear.app/acme/issue/ENG-2/other-slug", "ENG-2", null, null)))
        assertEquals(listOf(TicketKey("linear", "uuid-2")), book.view("a").tracked.map { it.key })
    }

    @Test fun anUnknownRefWithoutAUrlIsReported() {
        val out = book.track("a", listOf("CU-999"), TicketStatus.WORKING, null, null, null, 1)
        assertTrue(out.tickets.isEmpty())
        assertEquals(listOf("CU-999"), out.unknown)
    }

    @Test fun anArrayQueuesAllAndLeavesCurrentAlone() {
        book.spotted("a", result(*(1..12).map { spotted("s$it", parent = "p") }.toTypedArray()))
        val out = book.track("a", (1..12).map { "S$it" }, TicketStatus.QUEUED, null, null, current = true, now = 1)
        assertEquals(12, out.tickets.size)
        assertNull(book.view("a").current)
    }

    @Test fun twoChatsShareOneRecord() {
        book.spotted("a", result(spotted("t1")))
        book.spotted("b", result(spotted("t1")))
        book.track("a", listOf("T1"), TicketStatus.IN_REVIEW, null, "#57", null, 1)
        assertEquals(TicketStatus.IN_REVIEW, book.view("b").seen.single().status)
        assertEquals(listOf("a", "b"), book.holders(key("t1")))
    }

    @Test fun removingATrackedTicketLeavesItSeenSoAllCanAddItBack() {
        book.spotted("a", result(spotted("t1")))
        book.track("a", listOf("T1"), TicketStatus.WORKING, null, null, null, 1)
        assertTrue(book.remove("a", key("t1")))
        assertNull(book.view("a").current)
        assertTrue(book.view("a").tracked.isEmpty())
        assertEquals(listOf(key("t1")), book.view("a").seen.map { it.key })
    }

    @Test fun removingASeenTicketDropsTheRecordOnlyWhenNoChatHoldsIt() {
        book.spotted("a", result(spotted("t1")))
        book.spotted("b", result(spotted("t1")))
        assertTrue(book.remove("a", key("t1")))
        assertTrue(book.ticket(key("t1")) != null)
        book.remove("b", key("t1"))
        assertNull(book.ticket(key("t1")))
    }

    @Test fun aParentStaysWhileItsSubticketsAreHeld() {
        book.spotted("a", result(spotted("p"), spotted("s1", parent = "p")))
        book.remove("a", key("p"))
        assertTrue(book.ticket(key("p")) != null)
    }

    @Test fun seenIsCappedOldestFirstButKeepsTheCurrentResult() {
        book.spotted("a", result(*(1..25).map { spotted("old$it") }.toTypedArray()))
        book.spotted("a", result(*(1..20).map { spotted("new$it") }.toTypedArray()))
        val seen = book.view("a").seen.map { it.key.id }
        assertEquals(TicketBook.MAX_SEEN, seen.size)
        assertTrue((1..20).all { "new$it" in seen })
        assertFalse("old1" in seen)
    }

    @Test fun aSearchUpdatesHeldTicketsWithoutAddingSeen() {
        book.spotted("a", result(spotted("t1")))
        book.spotted("a", result(spotted("t1").copy(trackerStatus = "done"), spotted("t2"), seen = false))
        assertEquals("done", book.ticket(key("t1"))!!.trackerStatus)
        assertNull(book.ticket(key("t2")))
    }

    @Test fun theUserCanSetStatusAndAddASeenTicket() {
        book.spotted("a", result(spotted("t1")))
        assertTrue(book.add("a", key("t1")))
        assertEquals(TicketStatus.QUEUED, book.view("a").tracked.single().status)
        assertTrue(book.setStatus("a", key("t1"), TicketStatus.BLOCKED, 9))
        assertEquals(Ticket.USER, book.ticket(key("t1"))!!.changedBy)
    }

    @Test fun doneTicketsSortLast() {
        book.spotted("a", result(spotted("t1"), spotted("t2")))
        book.track("a", listOf("T1"), TicketStatus.DONE, null, null, null, 1)
        book.track("a", listOf("T2"), TicketStatus.WORKING, null, null, null, 2)
        assertEquals(listOf("t2", "t1"), book.view("a").tracked.map { it.key.id })
    }

    @Test fun aChatMovesToItsNewSession() {
        book.spotted("a", result(spotted("t1")))
        book.moveChat("a", "a2")
        assertTrue(book.view("a").seen.isEmpty())
        assertEquals(1, book.view("a2").seen.size)
    }

    @Test fun roundTripsThroughJson() {
        book.spotted("a", result(spotted("p"), spotted("s1", parent = "p")))
        book.track("a", listOf("S1"), TicketStatus.WORKING, "step", "#5", null, 3)
        val loaded = TicketBook.fromJson(book.toJson())!!
        assertEquals(book.view("a"), loaded.view("a"))
    }

    @Test fun badStateLoadsAsNull() {
        assertNull(TicketBook.fromJson("not json"))
        assertNull(TicketBook.fromJson("""{"version":99,"tickets":[],"chats":{}}"""))
    }

    private fun issue(repo: String, id: String) = Spotted(TicketKey("github", id), "Issue in $repo", "https://github.com/$repo/issues/88", "#88", "open", null)

    @Test fun trackingAnIssueByUrlLeavesTheSameNumberInAnotherRepoAlone() {
        book.spotted("a", result(issue("c/d", "900")))
        val out = book.track("a", listOf("https://github.com/a/b/issues/88"), TicketStatus.WORKING, null, null, null, 1)
        assertEquals(TicketKey("github", "a/b#88"), out.tickets.single().key)
        assertNull(book.ticket(TicketKey("github", "900"))!!.status)
    }

    @Test fun anotherReposIssueDoesNotFillABareIssue() {
        book.track("a", listOf("https://github.com/a/b/issues/88"), TicketStatus.WORKING, null, null, null, 1)
        book.spotted("a", result(issue("c/d", "900")))
        val bare = book.ticket(TicketKey("github", "a/b#88"))!!
        assertNull(bare.title)
        assertEquals("https://github.com/a/b/issues/88", bare.url)
        assertEquals("Issue in c/d", book.ticket(TicketKey("github", "900"))!!.title)
    }

    @Test fun aTitleGivenWithAUrlNamesTheBareRecordAndAToolResultStillFillsIt() {
        val url = "https://github.com/a/b/issues/88"
        val out = book.track("a", listOf(url), TicketStatus.QUEUED, null, null, null, 1, titles = mapOf(url to "Fix the build"))
        assertEquals("Fix the build", out.tickets.single().title)
        book.spotted("a", result(issue("a/b", "800")))
        assertEquals(listOf(TicketKey("github", "800")), book.view("a").tracked.map { it.key })
        assertEquals("Issue in a/b", book.view("a").tracked.single().title)
    }

    @Test fun aGivenTitleLeavesATrackersTitleAlone() {
        book.spotted("a", result(spotted("t1")))
        book.track("a", listOf("T1"), TicketStatus.WORKING, null, null, null, 1, titles = mapOf("T1" to "Other"))
        assertEquals("Title t1", book.ticket(key("t1"))!!.title)
    }

    @Test fun theSameReposIssueStillFillsABareIssue() {
        book.track("a", listOf("https://github.com/a/b/issues/88"), TicketStatus.WORKING, null, null, null, 1)
        book.spotted("a", result(issue("a/b", "800")))
        assertEquals(listOf(TicketKey("github", "800")), book.view("a").tracked.map { it.key })
    }

    @Test fun aCurrentTicketSetToDoneIsNoLongerCurrent() {
        book.spotted("a", result(spotted("t1"), spotted("t2")))
        book.track("a", listOf("T1"), TicketStatus.WORKING, null, null, null, 1)
        book.track("a", listOf("T1"), TicketStatus.DONE, null, null, null, 2)
        assertNull(book.view("a").current)
        book.track("a", listOf("T2"), TicketStatus.WORKING, null, null, null, 3)
        book.track("a", listOf("T1", "T2"), TicketStatus.DONE, null, null, null, 4)
        assertNull(book.view("a").current)
    }

    @Test fun theUserSettingTheCurrentTicketToDoneClearsCurrent() {
        book.spotted("a", result(spotted("t1")))
        book.track("a", listOf("T1"), TicketStatus.WORKING, null, null, null, 1)
        book.setStatus("a", key("t1"), TicketStatus.DONE, 2)
        assertNull(book.view("a").current)
    }

    @Test fun doneLeavesAnotherCurrentTicketAlone() {
        book.spotted("a", result(spotted("t1"), spotted("t2")))
        book.track("a", listOf("T1"), TicketStatus.WORKING, null, null, null, 1)
        book.track("a", listOf("T2"), TicketStatus.DONE, null, null, null, 2)
        assertEquals(key("t1"), book.view("a").current)
    }

    @Test fun aTicketKeepsTheSubagentsItWasHandedToOnceEachAndFollowsAMovedChat() {
        val book = TicketBook()
        book.spotted("a", result(spotted("t1")))
        book.track("a", listOf("T1"), TicketStatus.WORKING, null, null, null, 1, agent = "Build the form")
        book.track("a", listOf("T1"), TicketStatus.WORKING, null, null, null, 2, agent = "Review it")
        book.track("a", listOf("T1"), TicketStatus.WORKING, null, null, null, 3, agent = "Build the form")
        book.track("a", listOf("T1"), TicketStatus.IN_REVIEW, null, null, null, 4)
        assertEquals(listOf(AgentLink("a", "Review it"), AgentLink("a", "Build the form")), book.ticket(key("t1"))!!.agents)
        book.moveChat("a", "a2")
        assertEquals(listOf("a2", "a2"), book.ticket(key("t1"))!!.agents.map { it.session })
        assertEquals(book.ticket(key("t1"))!!.agents, TicketBook.fromJson(book.toJson())!!.ticket(key("t1"))!!.agents)
    }

    @Test fun aTicketKeepsOnlyTheLastSubagents() {
        val book = TicketBook()
        book.spotted("a", result(spotted("t1")))
        (1..TicketBook.MAX_AGENTS + 2).forEach { book.track("a", listOf("T1"), TicketStatus.WORKING, null, null, null, it.toLong(), agent = "A$it") }
        assertEquals((3..TicketBook.MAX_AGENTS + 2).map { "A$it" }, book.ticket(key("t1"))!!.agents.map { it.name })
    }
}
