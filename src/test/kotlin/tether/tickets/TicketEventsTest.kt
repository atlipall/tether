package tether.tickets

import tether.session.ChatItem.TicketEvent
import tether.session.ChatItem.TicketEvent.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TicketEventsTest {
    private fun t(display: String, pr: String? = null) = Ticket(TicketKey("clickup", display), "T", null, display, pr = pr)

    @Test fun aReplyRoundTripsIntoAnEventRow() {
        val reply = TicketEvents.reply(listOf(t("CU-412", "#57")), TicketStatus.IN_REVIEW, null, listOf("'Review fixes', Working"), emptyList())
        assertEquals(TicketEvent("e", listOf("CU-412"), "In review", "#57", null, Source.OWN), TicketEvents.fromReply("e", reply))
    }

    @Test fun subticketsNameTheirParent() {
        val reply = TicketEvents.reply(listOf(t("CU-501"), t("CU-502")), TicketStatus.QUEUED, "CU-400", emptyList(), listOf("CU-999"))
        assertEquals(TicketEvent("e", listOf("CU-501", "CU-502"), "Queued", null, "CU-400", Source.OWN), TicketEvents.fromReply("e", reply))
    }

    @Test fun aReplyThatTrackedNothingIsNoRow() {
        assertNull(TicketEvents.fromReply("e", TicketEvents.reply(emptyList(), TicketStatus.WORKING, null, emptyList(), listOf("CU-9"))))
        assertNull(TicketEvents.fromReply("e", "something else"))
    }

    @Test fun noteLinesRoundTrip() {
        val note = TicketEvents.NOTE_HEADER + "\n" +
            TicketEvents.noteLine(t("CU-412", "#57").copy(status = TicketStatus.IN_REVIEW, changedBy = "s2"), "Recipe polish") + "\n" +
            TicketEvents.noteLine(t("CU-413").copy(status = TicketStatus.BLOCKED, changedBy = Ticket.USER), null)
        assertEquals(
            listOf(
                TicketEvent("n-0", listOf("CU-412"), "In review", "#57", null, Source.OTHER, "Recipe polish"),
                TicketEvent("n-1", listOf("CU-413"), "Blocked", null, null, Source.USER),
            ),
            TicketEvents.fromNote("n-", note),
        )
    }

    @Test fun aPrWithSpacesStillRoundTrips() {
        val reply = TicketEvents.reply(listOf(t("CU-412", "#57 and #58")), TicketStatus.IN_REVIEW, null, emptyList(), emptyList())
        assertEquals(TicketEvent("e", listOf("CU-412"), "In review", "#57 and #58", null, Source.OWN), TicketEvents.fromReply("e", reply))
        val note = TicketEvents.NOTE_HEADER + "\n" +
            TicketEvents.noteLine(t("CU-412", "PR (draft) #57").copy(status = TicketStatus.IN_REVIEW, changedBy = Ticket.USER), null)
        assertEquals(listOf(TicketEvent("n-0", listOf("CU-412"), "In review", "PR (draft) #57", null, Source.USER)), TicketEvents.fromNote("n-", note))
    }
}
