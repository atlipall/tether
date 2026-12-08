package tether.tickets

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class TicketMessagesTest {
    private val parent = Ticket(TicketKey("clickup", "p"), "Recipe page polish", "https://x/p", "CU-400")
    private val t = Ticket(TicketKey("clickup", "t1"), "One", "https://x/t1", "CU-412", TicketStatus.IN_REVIEW, "tests", "in review", "#57", parent.key, 9, "b")

    @Test fun snapshotCarriesEverythingThePopoverShows() {
        val json = TicketMessages.snapshot(
            TicketBook.ChatView(listOf(t), emptyList(), t.key), parentOf = { parent }, others = { listOf(TicketMessages.Other("Review fixes", "cu-412", true)) },
            lastBy = { "Review fixes" }, self = "a", cards = true,
        )
        assertEquals("tickets", json["type"]!!.jsonPrimitive.content)
        assertEquals("true", json["cards"]!!.jsonPrimitive.content)
        assertEquals("clickup:t1", json["current"]!!.jsonPrimitive.content)
        val o = json["tracked"]!!.jsonArray.single().jsonObject
        assertEquals("in_review", o["status"]!!.jsonPrimitive.content)
        assertEquals("In review", o["statusLabel"]!!.jsonPrimitive.content)
        assertEquals("CU-400", o["parentDisplayId"]!!.jsonPrimitive.content)
        assertEquals("Review fixes", o["lastChange"]!!.jsonObject["by"]!!.jsonPrimitive.content)
        assertEquals("cu-412", o["alsoIn"]!!.jsonArray.single().jsonObject["folder"]!!.jsonPrimitive.content)
    }

    @Test fun tabTitleAddsTheCurrentTicket() {
        assertEquals("Recipe polish · CU-412", TicketMessages.tabTitle("Recipe polish", t))
        assertEquals("Recipe polish", TicketMessages.tabTitle("Recipe polish", null))
    }

    @Test fun snapshotCarriesTheSubagentsAndWhatOtherChatsAreDoing() {
        val json = TicketMessages.snapshot(
            TicketBook.ChatView(listOf(t), emptyList(), null), parentOf = { null },
            others = { listOf(TicketMessages.Other("Review fixes", "tether", false, TicketMessages.Activity.NEEDS_YOU)) },
            lastBy = { null }, self = "a", cards = false,
            agentsOf = { listOf(TicketMessages.AgentView("Build the form", "Explore", TicketMessages.AgentView.State.RUNNING, "Edit", null), TicketMessages.AgentView("Review it", null, TicketMessages.AgentView.State.DONE, null, "Review fixes")) },
        )
        val o = json["tracked"]!!.jsonArray.single().jsonObject
        assertEquals("needs_you", o["alsoIn"]!!.jsonArray.single().jsonObject["activity"]!!.jsonPrimitive.content)
        val agents = o["agents"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("Build the form", "Review it"), agents.map { it["name"]!!.jsonPrimitive.content })
        assertEquals(listOf("Explore", "running", "Edit"), listOf("kind", "state", "lastTool").map { agents[0][it]!!.jsonPrimitive.content })
        assertEquals(setOf("name", "state", "chat"), agents[1].keys)
    }
}
