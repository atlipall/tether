package tether.tickets

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.io.File

class IssueTitlesTest : BasePlatformTestCase() {
    private val store get() = TicketStore.getInstance(project)
    private val asked = mutableListOf<List<String>>()
    private var answer: String? = """{"title":"Danish translation","state":"OPEN"}"""
    private val titles get() = IssueTitles(store, { File(".") }, { _, args -> asked += args; answer }, { it() })

    override fun setUp() {
        super.setUp()
        store.loadState(TicketStore.State())
        store.deliver = { it() }
    }

    private fun issue() = store.read { it.view("a").tracked.single() }

    fun testAnUntitledIssueGetsItsTitleAndStateFromGh() {
        store.track("a", listOf("https://github.com/a/b/issues/41"), TicketStatus.WORKING, null, null, null)
        val filler = titles
        filler.fill()
        assertEquals("Danish translation", issue().title)
        assertEquals("open", issue().trackerStatus)
        assertEquals(listOf("issue", "view", "https://github.com/a/b/issues/41", "--json", "title,state"), asked.single())
        filler.fill()
        assertEquals("each issue is asked about once", 1, asked.size)
    }

    fun testATitledIssueOrAnotherTrackerIsNotAskedAbout() {
        store.track("a", listOf("https://github.com/a/b/issues/1"), TicketStatus.WORKING, null, null, null, mapOf("https://github.com/a/b/issues/1" to "Given"))
        store.track("a", listOf("https://linear.app/t/issue/ENG-1/x"), TicketStatus.QUEUED, null, null, null)
        titles.fill()
        assertEquals(emptyList<List<String>>(), asked)
    }

    fun testNoAnswerLeavesTheIssueUntitled() {
        answer = null
        store.track("a", listOf("https://github.com/a/b/issues/41"), TicketStatus.WORKING, null, null, null)
        titles.fill()
        assertNull(issue().title)
        assertNull(IssueTitles.parse("""{"title":" ","state":"OPEN"}"""))
    }
}
