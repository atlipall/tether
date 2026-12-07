package tether.tickets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TicketUrlsTest {
    private fun key(url: String) = TicketUrls.bare(url)?.let { it.key to it.displayId }

    @Test fun knownTrackers() {
        assertEquals(TicketKey("clickup", "86c1x2a") to "86c1x2a", key("https://app.clickup.com/t/86c1x2a"))
        assertEquals(TicketKey("clickup", "86c1x2a") to "86c1x2a", key("https://app.clickup.com/t/9001/86c1x2a"))
        assertEquals(TicketKey("linear", "ENG-123") to "ENG-123", key("https://linear.app/acme/issue/ENG-123/fix-login"))
        assertEquals(TicketKey("jira", "PROJ-7") to "PROJ-7", key("https://acme.atlassian.net/browse/PROJ-7"))
        assertEquals(TicketKey("github", "acme/brew#88") to "#88", key("https://github.com/acme/brew/issues/88"))
        assertEquals(TicketKey("youtrack.acme.com", "AB-1") to "AB-1", key("https://youtrack.acme.com/issue/AB-1"))
    }

    @Test fun notAUrl() {
        assertNull(TicketUrls.bare("CU-412"))
        assertNull(TicketUrls.bare("ftp://x/y"))
        assertNull(TicketUrls.bare("https://app.clickup.com/"))
        assertNull(TicketUrls.bare("https://linear.app/acme/project/foo"))
    }
}
