package tether.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatLookupTest {
    private val me = ChatRef("c1", "main")
    private val pay = ChatRef("c2", "Payments")
    private val wt = ChatRef("c3", "wt-1")
    private val wt2 = ChatRef("c4", "wt-1")
    private val open = listOf(me, pay, wt, wt2)

    @Test fun findsByIdThenByTitle() {
        assertEquals(Resolution.One(pay), ChatLookup.resolve("c2", me, open))
        assertEquals(Resolution.One(pay), ChatLookup.resolve(" Payments ", me, open))
    }

    @Test fun anAmbiguousTitleListsTheIds() {
        val none = ChatLookup.resolve("wt-1", me, open) as Resolution.None
        assertTrue(none.reason, none.reason.contains("c3") && none.reason.contains("c4"))
    }

    @Test fun aChatCannotNameItself() {
        assertTrue(ChatLookup.resolve("main", me, open) is Resolution.None)
        assertTrue(ChatLookup.resolve("c1", me, open) is Resolution.None)
    }

    @Test fun anUnknownNameListsTheOpenChats() {
        val none = ChatLookup.resolve("nope", me, open) as Resolution.None
        assertTrue(none.reason, none.reason.contains("\"Payments\" (c2)"))
    }
}
