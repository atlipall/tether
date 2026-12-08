package tether.ui

import tether.git.Worktree
import tether.session.ChatSpec
import tether.session.SessionSummary
import org.junit.Assert.assertEquals
import org.junit.Test

class NewChatChoicesTest {
    private val main = Worktree("/p", "main", isMain = true)
    private val wt = Worktree("/p/.claude/worktrees/wt-1", "worktree-wt-1", isMain = false)
    private val detached = Worktree("/elsewhere/co", null, isMain = false)

    @Test fun withGitOffersNewWorktreeAndEachLinkedWorktree() = assertEquals(
        listOf(
            NewChatChoice.NewWorktree,
            NewChatChoice.Open("In worktree wt-1 (worktree-wt-1)", ChatSpec("wt-1", "/p/.claude/worktrees/wt-1")),
            NewChatChoice.Open("In worktree co", ChatSpec("co", "/elsewhere/co")),
        ),
        NewChatChoices.build("/p", listOf(main, wt, detached)))

    @Test fun worktreeThatIsTheProjectItselfIsNotListed() = assertEquals(
        listOf(NewChatChoice.NewWorktree),
        NewChatChoices.build("/p/wt", listOf(Worktree("/p", "main", true), Worktree("/p/wt", "feature", false))))

    @Test fun worktreeSpelledDifferentlyFromTheProjectIsNotListed() = assertEquals(
        listOf(NewChatChoice.NewWorktree),
        NewChatChoices.build("/p/wt", listOf(Worktree("/p/wt/", "feature", false), Worktree("/p/./wt", "feature", false))))

    @Test fun openChatForFindsTheChatHoldingTheSession() {
        val open = listOf<Pair<String?, String>>(null to "a", "s1" to "b", "s2" to "c")
        assertEquals("c", NewChatChoices.openChatFor("s2", open))
        assertEquals(null, NewChatChoices.openChatFor("s3", open))
        assertEquals(null, NewChatChoices.openChatFor("s1", emptyList<Pair<String?, String>>()))
    }

    @Test fun historyCardsShowTheCheckoutEachSessionRanIn() {
        val inProject = SessionSummary("a", "hello", 7, "/p/")
        val inWorktree = SessionSummary("b", "fix bug", 5, "/p/.claude/worktrees/wt-1", customTitle = "Login fix")
        assertEquals(
            listOf(
                HistoryRow.Session(inProject, "main", inWorktree = false),
                HistoryRow.Session(inWorktree, "wt-1", inWorktree = true),
                HistoryRow.Archived,
            ),
            NewChatChoices.history(listOf(inProject, inWorktree), "/p", archived = false))
    }

    @Test fun worktreeNamedMainIsStillAWorktree() =
        assertEquals(true, NewChatChoices.card(SessionSummary("a", "x", 1, "/p/.claude/worktrees/main"), "/p").inWorktree)

    @Test fun pastSessionsAlwaysOfferTheArchivedOnes() =
        assertEquals(listOf(HistoryRow.Archived), NewChatChoices.history(emptyList(), "/p", archived = false))

    @Test fun archivedListHasNoArchivedRow() =
        assertEquals(emptyList<HistoryRow>(), NewChatChoices.history(emptyList(), "/p", archived = true))

    @Test fun searchMatchesTheCustomTitleAndPlace() = assertEquals(
        "Login fix wt-1",
        NewChatChoices.card(SessionSummary("b", "x", 5, "/p/wt-1", customTitle = "Login fix"), "/p").searchText)
}
