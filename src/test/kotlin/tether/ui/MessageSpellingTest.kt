package tether.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase

class MessageSpellingTest : BasePlatformTestCase() {
    private val misspelled = setOf("becuase", "recieve", "wrold")

    private fun typos(text: String) = MessageSpelling.typos(text) { it.lowercase() in misspelled }.map { it.substring(text) }

    fun testFindsMisspelledWordsInProse() = assertEquals(listOf("becuase", "recieve"), typos("Please fix becuase bug so we recieve it."))

    fun testGivesTheRangeOfEachTypo() {
        val text = "hello wrold"
        assertEquals(listOf(6 to 11), MessageSpelling.typos(text) { it == "wrold" }.map { it.startOffset to it.endOffset })
    }

    fun testSkipsInlineCodeAndCodeBlocks() =
        assertEquals(listOf("wrold"), typos("Call `becuase()` then\n```\nrecieve()\n```\nwrold"))

    fun testSkipsCodeStillBeingTyped() = assertEquals(emptyList<String>(), typos("see `becuase"))

    fun testSkipsMentionsPathsLinksAndFileNames() =
        assertEquals(emptyList<String>(), typos("@src/becuase.kt and lib/recieve/x and https://wrold.example and becuase.kt and becuase_x"))

    fun testSkipsALeadingCommand() = assertEquals(listOf("becuase"), typos("/recieve becuase"))

    fun testProseRangesAreWhatIsLeftBetweenSkippedParts() {
        val text = "a `b` c"
        assertEquals(listOf("a ", " c"), MessageSpelling.proseRanges(text).map { it.substring(text) })
    }
}
