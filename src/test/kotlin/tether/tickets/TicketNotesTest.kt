package tether.tickets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TicketNotesTest {
    private var tickets = listOf<Ticket>()
    private val notes = TicketNotes(read = { tickets }, chatName = { if (it == "b") "Review fixes" else null })
    private fun t(status: TicketStatus, at: Long, by: String) = Ticket(TicketKey("clickup", "t1"), "T", null, "CU-1", status = status, changedAt = at, changedBy = by)

    @Test fun theFirstMessageOnlyLearns() {
        tickets = listOf(t(TicketStatus.WORKING, 1, "b"))
        assertNull(notes.note("a"))
    }

    @Test fun anotherChatsChangeIsReportedOnce() {
        tickets = listOf(t(TicketStatus.WORKING, 1, "a"))
        notes.note("a")
        tickets = listOf(t(TicketStatus.IN_REVIEW, 2, "b"))
        assertEquals(TicketEvents.NOTE_HEADER + "\n- CU-1: In review in chat 'Review fixes'", notes.note("a"))
        assertNull(notes.note("a"))
    }

    @Test fun ownChangesAreNeverReported() {
        tickets = listOf(t(TicketStatus.WORKING, 1, "a"))
        notes.note("a")
        tickets = listOf(t(TicketStatus.DONE, 2, "a"))
        assertNull(notes.note("a"))
    }

    @Test fun theUsersChangeIsReportedToEveryChatIncludingItsOwn() {
        tickets = listOf(t(TicketStatus.WORKING, 1, "a"))
        notes.note("a")
        tickets = listOf(t(TicketStatus.BLOCKED, 2, Ticket.USER))
        assertEquals(TicketEvents.NOTE_HEADER + "\n- CU-1: Blocked, set by the user", notes.note("a"))
    }

    @Test fun repeatedChangesCollapseToTheLatest() {
        tickets = listOf(t(TicketStatus.WORKING, 1, "a"))
        notes.note("a")
        tickets = listOf(t(TicketStatus.IN_REVIEW, 2, "b"))
        tickets = listOf(t(TicketStatus.DONE, 3, "b"))
        assertEquals(TicketEvents.NOTE_HEADER + "\n- CU-1: Done in chat 'Review fixes'", notes.note("a"))
    }
}
