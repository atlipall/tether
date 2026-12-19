package tether.messaging

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tether.session.ChatItem
import tether.session.ToolStatus

class ChatPagesTest {
    private fun user(i: Int) = ChatItem.UserText("u$i", "ask $i")
    private fun reply(i: Int, text: String = "answer $i") = ChatItem.AssistantText("a$i", text, streaming = false)

    private fun tool(id: String, input: JsonObject, parentId: String? = null) = ChatItem.ToolCall(
        id = id,
        name = "Bash",
        input = input,
        filePath = null,
        status = ToolStatus.DONE,
        permissionRequestId = null,
        resultPreview = null,
        hasDiff = false,
        parentId = parentId,
    )

    @Test fun newestFirstWithACursorToOlderEntries() {
        val items = (1..3).flatMap { listOf(user(it), reply(it)) }
        val page = ChatPages.page(items, limit = 2, before = null)
        assertEquals(listOf("Reply: answer 3", "User: ask 3"), page.lines)
        assertEquals(4, page.before)
        val older = ChatPages.page(items, limit = 10, before = page.before)
        assertEquals("Reply: answer 2", older.lines.first())
        assertNull(older.before)
    }

    @Test fun aStreamingFragmentIsLeftOut() {
        val items = listOf(user(1), ChatItem.AssistantText("a1", "half an ans", streaming = true))
        assertEquals(listOf("User: ask 1"), ChatPages.page(items, 20, null).lines)
    }

    @Test fun aLongReplyIsCut() {
        val line = ChatPages.page(listOf(reply(1, "x".repeat(2500))), 20, null).lines.single()
        assertTrue(line, line.endsWith("… [cut: 500 more characters]"))
        assertEquals("Reply: ".length + 2000 + "… [cut: 500 more characters]".length, line.length)
    }

    @Test fun toolCallsAreOneLineAndSubagentWorkIsLeftOut() {
        val call = tool("t1", buildJsonObject { put("description", "Run tests"); put("command", "./gradlew test") })
        val inner = tool("t2", buildJsonObject { put("file_path", "/a") }, parentId = "t9")
        assertEquals(listOf("Tool: Bash — Run tests (done)"), ChatPages.page(listOf(call, inner), 20, null).lines)
    }

    @Test fun aMessageFromAnotherChatIsLabelled() {
        val text = ChatMessages.compose(ChatRef("c2", "Payments"), 1, "rerun")
        assertEquals(listOf("From \"Payments\" (c2): rerun"), ChatPages.page(listOf(ChatItem.UserText("u1", text)), 20, null).lines)
    }

    @Test fun noticesAreLeftOut() {
        assertEquals(emptyList<String>(), ChatPages.page(listOf(ChatItem.Notice("n", "Interrupted", false)), 20, null).lines)
    }
}
