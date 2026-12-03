package tether.context

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachedFilesTest {
    @Test fun noPathsMakeNoNote() {
        assertNull(AttachedFiles.note(emptyList()))
    }

    @Test fun theNoteQuotesEachPathAndReadsBackTheSame() {
        val paths = listOf("/Users/me/Q3 report.pdf", "/var/log/app.log", "/Users/me/project/docs")
        val note = AttachedFiles.note(paths)!!
        assertEquals(
            "[IDE] The user attached these to the message (read them as needed): " +
                "`/Users/me/Q3 report.pdf`, `/var/log/app.log`, `/Users/me/project/docs`.",
            note,
        )
        assertEquals(paths, AttachedFiles.paths(note))
    }

    @Test fun otherTextIsNotANote() {
        assertNull(AttachedFiles.paths("[IDE] The user is looking at Foo.kt, caret at line 1:1."))
        assertNull(AttachedFiles.paths("Look at `/tmp/x`"))
    }

    @Test fun pathsThatWouldBreakTheQuotingAreRefused() {
        assertTrue(AttachedFiles.canQuote("/tmp/a b/c.txt"))
        assertFalse(AttachedFiles.canQuote("/tmp/a`b.txt"))
        assertFalse(AttachedFiles.canQuote("/tmp/a\nb.txt"))
        assertFalse(AttachedFiles.canQuote(""))
    }
}
