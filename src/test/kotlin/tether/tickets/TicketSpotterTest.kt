package tether.tickets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TicketSpotterTest {
    private fun fixture(name: String) = javaClass.getResource("/tickets/$name")!!.readText()

    @Test fun trackerComesFromTheServerName() {
        assertEquals("clickup", TicketSpotter.trackerOf("mcp__claude_ai_ClickUp__clickup_get_task"))
        assertEquals("linear", TicketSpotter.trackerOf("mcp__linear-server__get_issue"))
        assertEquals("jira", TicketSpotter.trackerOf("mcp__atlassian__getJiraIssue"))
        assertEquals("github", TicketSpotter.trackerOf("mcp__github__get_issue"))
        assertEquals("youtrack", TicketSpotter.trackerOf("mcp__YouTrack__get_issue"))
        assertNull(TicketSpotter.trackerOf("mcp__tether__diagnostics"))
        assertNull(TicketSpotter.trackerOf("Bash"))
    }

    @Test fun aClickUpTaskIsOneSeenTicket() {
        val r = TicketSpotter.spot("clickup", fixture("clickup-get-task.json"))!!
        val t = r.tickets.single()
        assertEquals(TicketKey("clickup", "86c1x2a"), t.key)
        assertEquals("CU-412", t.displayId)
        assertEquals("Show hop schedule grouped by addition", t.title)
        assertEquals("https://app.clickup.com/t/86c1x2a", t.url)
        assertEquals("in review / qa", t.trackerStatus)
        assertEquals(setOf(t.key), r.addsSeen)
    }

    @Test fun subtasksAreAllSeenWithTheirParentEvenPastTheListLimit() {
        val r = TicketSpotter.spot("clickup", fixture("clickup-get-task-subtasks.json"))!!
        assertEquals(13, r.tickets.size)
        val parent = TicketKey("clickup", "86c1x00")
        assertEquals(12, r.tickets.count { it.parent == parent })
        assertEquals(13, r.addsSeen.size)
    }

    @Test fun aLongSearchUpdatesButAddsNoSeen() {
        val r = TicketSpotter.spot("clickup", fixture("clickup-filter-tasks.json"))!!
        assertEquals(12, r.tickets.size)
        assertTrue(r.addsSeen.isEmpty())
    }

    @Test fun aListWhoseItemsShareAParentIsSubtickets() {
        val items = (1..12).joinToString(",") { """{"id":"c$it","name":"T$it","url":"https://app.clickup.com/t/c$it","parent":"p1"}""" }
        val r = TicketSpotter.spot("clickup", """{"tasks":[$items]}""")!!
        assertEquals(12, r.addsSeen.size)
        assertTrue(r.tickets.all { it.parent == TicketKey("clickup", "p1") })
    }

    @Test fun subtasksStayWithTheirOwnParentWhenAnEarlierItemIsDropped() {
        val list = """{"tasks":[
            {"id":"x","name":"no url","subtasks":[{"id":"s1","name":"Orphan","url":"https://x/s1"}]},
            {"id":"A","name":"Ticket A","url":"https://x/A","subtasks":[{"id":"a1","name":"Child of A","url":"https://x/a1"}]}
        ]}"""
        val r = TicketSpotter.spot("clickup", list)!!
        assertEquals(listOf(TicketKey("clickup", "A")), r.tickets.filter { it.parent == null }.map { it.key })
        val child = r.tickets.single { it.key.id == "a1" }
        assertEquals(TicketKey("clickup", "A"), child.parent)
        assertTrue(r.tickets.none { it.key.id == "s1" })
        assertTrue(r.tickets.none { it.key.id == "x" })
    }

    @Test fun linearIssueAndChildrenWithoutUrls() {
        val r = TicketSpotter.spot("linear", fixture("linear-get-issue.json"))!!
        val (issue, child) = r.tickets
        assertEquals("ENG-123", issue.displayId)
        assertEquals("In Progress", issue.trackerStatus)
        assertEquals("ENG-124", child.displayId)
        assertNull(child.url)
        assertEquals(issue.key, child.parent)
    }

    @Test fun aShortListIsSeen() {
        assertEquals(3, TicketSpotter.spot("linear", fixture("linear-list-issues.json"))!!.addsSeen.size)
    }

    @Test fun jiraReadsTheFieldsObject() {
        val r = TicketSpotter.spot("jira", fixture("jira-get-issue.json"))!!
        val (issue, sub) = r.tickets
        assertEquals("PROJ-7", issue.displayId)
        assertEquals("https://acme.atlassian.net/browse/PROJ-7", issue.url)
        assertEquals("Export fails on empty sheet", issue.title)
        assertEquals("In Review", issue.trackerStatus)
        assertEquals("PROJ-8", sub.displayId)
        assertEquals(issue.key, sub.parent)
    }

    @Test fun aRestSelfUrlIsNeverTheTicketsUrl() {
        assertNull(TicketSpotter.spot("jira", """{"id":"1","name":"No key","self":"https://acme.atlassian.net/rest/api/3/issue/1"}"""))
    }

    @Test fun githubPrefersTheHtmlUrlAndShowsTheNumber() {
        val t = TicketSpotter.spot("github", fixture("github-get-issue.json"))!!.tickets.single()
        assertEquals("#88", t.displayId)
        assertEquals("https://github.com/acme/brew/issues/88", t.url)
        assertEquals("open", t.trackerStatus)
    }

    @Test fun nestedStatusObject() {
        val t = TicketSpotter.spot("clickup", """{"id":"a","name":"A","url":"https://x/a","status":{"status":"to do"}}""")!!.tickets.single()
        assertEquals("to do", t.trackerStatus)
    }

    @Test fun nothingUsable() {
        assertNull(TicketSpotter.spot("clickup", "Task updated."))
        assertNull(TicketSpotter.spot("clickup", """{"id":"a","name":"A","url":"https://x/a","sta"""))
        assertNull(TicketSpotter.spot("clickup", """{"ok":true}"""))
        assertNull(TicketSpotter.spot("clickup", """{"id":"a","name":"no url"}"""))
    }

    @Test fun statusParsesLabelsAndIds() {
        assertEquals(TicketStatus.IN_REVIEW, TicketStatus.parse("In review"))
        assertEquals(TicketStatus.NEEDS_YOU, TicketStatus.parse("needs_you"))
        assertNull(TicketStatus.parse("Shipped"))
    }
}
