package tether.messaging

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tether.session.ChatItem

class ChatToolsTest {
    private val pay = ChatSummary(ChatRef("c2", "Payments"), "Claude", ChatStatus.IDLE, "/p", "feat/pay", "CU-1", canReply = true)
    private val sends = mutableListOf<Triple<Int, String, String>>()
    private val directory = object : ChatDirectory {
        override fun others(caller: Int) = listOf(pay)
        override fun find(caller: Int, query: String) =
            if (query == "c2") Lookup.Found(pay, listOf(ChatItem.UserText("u1", "hello"))) else Lookup.Missing("No open chat is called \"$query\".")
        override fun send(caller: Int, query: String, text: String): Delivery {
            sends += Triple(caller, query, text)
            return Delivery.Queued(pay.ref)
        }
    }
    private val tools = chatTools(directory) { 1 }.associateBy { it.name }

    @Test fun listShowsEachOtherChatsStatusLine() {
        val out = tools.getValue("list_chats").call(buildJsonObject {})
        assertEquals("\"Payments\" (c2) · Claude · idle · /p · branch feat/pay · ticket CU-1", out.text)
    }

    @Test fun readGivesTheStatusLineThenTheEntries() {
        val out = tools.getValue("read_chat").call(buildJsonObject { put("chat", "c2") })
        assertEquals(listOf("\"Payments\" (c2) · Claude · idle · /p · branch feat/pay · ticket CU-1", "", "User: hello"), out.text.lines())
    }

    @Test fun readOfAnUnknownChatIsAnError() {
        val out = tools.getValue("read_chat").call(buildJsonObject { put("chat", "zzz") })
        assertTrue(out.isError)
    }

    @Test fun sendPassesTheCallerAndTellsTheOutcome() {
        val out = tools.getValue("send_message").call(buildJsonObject { put("chat", "Payments"); put("text", "rerun") })
        assertEquals(listOf(Triple(1, "Payments", "rerun")), sends)
        assertEquals("Queued for \"Payments\"; it'll run after its current turn.", out.text)
        assertFalse(out.isError)
    }

    @Test fun sendWithoutTextIsAnError() {
        assertTrue(tools.getValue("send_message").call(buildJsonObject { put("chat", "c2") }).isError)
        assertTrue(sends.isEmpty())
    }

    @Test fun allThreeRunWithoutAsking() {
        assertTrue(tools.values.all { it.readOnly })
    }
}
