package tether.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatMessagesTest {
    private val payments = ChatRef("c3", "Payments refactor")

    @Test fun composedTextParsesBackToSenderHopsAndBody() {
        val text = ChatMessages.compose(payments, 2, "Can you rerun the tests?\nThanks")
        assertEquals(Received(payments, 2, "Can you rerun the tests?\nThanks"), ChatMessages.parse(text))
    }

    @Test fun theHeaderNamesTheSenderAndHowToReply() {
        val text = ChatMessages.compose(payments, 1, "hi")
        assertEquals("Message from Tether chat \"Payments refactor\" (id c3, hop 1). Reply with Tether's send_message tool if it asks for something back.\n\nhi", text)
    }

    @Test fun aNameWithQuotesSurvives() {
        val ref = ChatRef("c1", "the \"big\" one")
        assertEquals(ref, ChatMessages.parse(ChatMessages.compose(ref, 1, "x"))!!.from)
    }

    @Test fun textTypedByTheUserIsNotAMessage() {
        assertNull(ChatMessages.parse("Message from Tether chat, as I said"))
        assertEquals(0, ChatMessages.hopsOf("plain"))
    }

    @Test fun aHeaderLaterInTheTextDoesNotCount() {
        assertNull(ChatMessages.parse("quote: " + ChatMessages.compose(payments, 1, "x")))
    }

    @Test fun anOverlongHopNumberIsNotAMessage() {
        assertNull(ChatMessages.parse(ChatMessages.compose(payments, 1, "x").replace("hop 1", "hop 99999999999")))
    }
}
