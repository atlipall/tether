package tether.ui

import tether.git.Worktree
import tether.git.canonicalPath
import tether.session.ChatNames
import tether.session.ChatSpec
import tether.session.SessionSummary

/** One row of the Chat in Worktree popup. The project itself is the title bar's `+`, so it is not offered here. */
sealed interface NewChatChoice {
    val text: String

    data class Open(override val text: String, val spec: ChatSpec) : NewChatChoice

    data object NewWorktree : NewChatChoice {
        override val text = "In a new worktree…"
    }
}

/** One row of the session history popup: a past session's card, or the way into the archived sessions. */
sealed interface HistoryRow {
    /** The text speed search matches against. */
    val searchText: String

    /** A session's card: its [summary] and the checkout it ran in, [place] ([ChatSpec.MAIN] unless [inWorktree]). */
    data class Session(val summary: SessionSummary, val place: String, val inWorktree: Boolean) : HistoryRow {
        val title: String get() = summary.customTitle ?: summary.title
        override val searchText get() = "$title $place"
    }

    data object Archived : HistoryRow {
        const val TEXT = "Archived Sessions…"
        override val searchText = TEXT
    }
}

object NewChatChoices {
    /** The rows for `git worktree list`'s [worktrees]: a new worktree, then each linked one other than the project. */
    fun build(projectDir: String, worktrees: List<Worktree>): List<NewChatChoice> = buildList {
        add(NewChatChoice.NewWorktree)
        val project = canonicalPath(projectDir)
        for (wt in worktrees.filterNot { it.isMain || canonicalPath(it.path) == project }) {
            val branch = wt.branch?.let { " ($it)" }.orEmpty()
            add(NewChatChoice.Open("In worktree ${wt.name}$branch", ChatSpec.existingWorktree(wt.path)))
        }
    }

    /**
     * The history popup's rows, newest first as [sessions] come. The past-sessions list ends with a row into the
     * archived ones; the [archived] list doesn't. Resolves each session's folder, so off the EDT.
     */
    fun history(sessions: List<SessionSummary>, projectDir: String, archived: Boolean): List<HistoryRow> =
        sessions.map { card(it, projectDir) } + if (archived) emptyList() else listOf(HistoryRow.Archived)

    /** [s]'s card, placed in the project or in the worktree named after its folder. */
    fun card(s: SessionSummary, projectDir: String): HistoryRow.Session {
        val inProject = ChatNames.isProjectFolder(s.folder, projectDir)
        return HistoryRow.Session(s, if (inProject) ChatSpec.MAIN else ChatNames.lastSegment(s.folder), !inProject)
    }

    /** The already-open chat running [sessionId], if any; resuming it a second time would write to the same transcript. */
    fun <T> openChatFor(sessionId: String, openChats: List<Pair<String?, T>>): T? =
        openChats.firstOrNull { it.first == sessionId }?.second
}
