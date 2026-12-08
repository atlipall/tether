package tether.ui

import tether.git.Worktree
import tether.git.WorktreeNames
import tether.session.Chat
import tether.session.ChatSpec
import tether.session.Chats
import tether.session.SessionSummary
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.InputValidatorEx
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.IPopupChooserBuilder
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.util.text.DateFormatUtil
import com.intellij.util.ui.JBDimension
import javax.swing.ListCellRenderer
import javax.swing.text.AbstractDocument
import javax.swing.text.AttributeSet
import javax.swing.text.DocumentFilter

/**
 * The popups that open a chat in a worktree or resume a past session. Their contents are computed off the EDT (git,
 * transcript files); [place] shows them.
 */
object NewChatPopup {
    /**
     * The worktrees to chat in, or a note that there are none without git. With no existing worktrees the only choice
     * is a new one, so its name is asked for straight away instead of through a one-row menu.
     */
    fun show(project: Project, tabs: ChatTabs, place: (JBPopup) -> Unit) {
        val chats = Chats.getInstance(project)
        background(project, { chats.worktrees.list() }, failed = "Couldn't list this project's worktrees") { worktrees ->
            if (worktrees == null) {
                place(JBPopupFactory.getInstance().createMessage("Worktrees need the project to be a git repository."))
                return@background
            }
            val choices = NewChatChoices.build(chats.projectDir, worktrees)
            val only = choices.singleOrNull()
            if (only != null) {
                chosen(project, tabs, only, worktrees)
            } else {
                place(listPopup(project, "Chat in Worktree", choices, NewChatChoice::text) { choice ->
                    chosen(project, tabs, choice, worktrees)
                })
            }
        }
    }

    private fun chosen(project: Project, tabs: ChatTabs, choice: NewChatChoice, worktrees: List<Worktree>) {
        val chats = Chats.getInstance(project)
        when (choice) {
            is NewChatChoice.Open -> tabs.open(choice.spec)
            NewChatChoice.NewWorktree ->
                background(project, { chats.worktrees.existingNames(worktrees) }, failed = "Couldn't read the existing worktrees") { existing ->
                    askWorktreeName(project, existing)?.let { tabs.open(ChatSpec.newWorktree(chats.projectDir, it)) }
                }
        }
    }

    /**
     * The past sessions of the project and its worktrees as cards, or with [archived] the archived ones (resuming one
     * unarchives it). The past list ends with a row into the archived list. A session already live in a tab is
     * selected instead of resumed again, also when it was opened while its transcript was being read in the
     * background: two claude processes would write one transcript. Which sessions are open is read on the EDT, so it
     * is current when the list is shown.
     */
    fun showHistory(project: Project, tabs: ChatTabs, place: (JBPopup) -> Unit, archived: Boolean = false) {
        val chats = Chats.getInstance(project)
        val rows = { chats.pastSessions(archived).let { NewChatChoices.history(it, chats.projectDir, archived) } }
        background(project, rows, failed = "Couldn't list the sessions") { found ->
            val sessions = found.filterIsInstance<HistoryRow.Session>()
            if (archived && sessions.isEmpty()) {
                place(JBPopupFactory.getInstance().createMessage("No archived sessions in this project or its worktrees."))
                return@background
            }
            val openIds = openSessions(chats).mapNotNullTo(HashSet()) { it.first }
            val popup = listPopup(project, if (archived) "Archived Sessions" else "Past Sessions", found, HistoryRow::searchText,
                renderer = HistoryCardRenderer(DateFormatUtil::formatPrettyDateTime, openIds),
                customize = {
                    setMinSize(JBDimension(HISTORY_WIDTH, 0)).setVisibleRowCount(HISTORY_ROWS)
                    if (sessions.isEmpty()) setAdText("No past sessions yet.")
                },
            ) { row ->
                when (row) {
                    HistoryRow.Archived -> showHistory(project, tabs, place, archived = true)
                    is HistoryRow.Session -> resume(project, tabs, row.summary, archived)
                }
            }
            place(popup)
        }
    }

    /** Opens [s] in a new tab (unarchiving it when it came from the [archived] list), or selects the tab it is open in. */
    private fun resume(project: Project, tabs: ChatTabs, s: SessionSummary, archived: Boolean) {
        val chats = Chats.getInstance(project)
        val selectOpen = { NewChatChoices.openChatFor(s.id, openSessions(chats))?.let(tabs::select) == true }
        if (selectOpen()) return
        val spec = ChatSpec.resume(chats.projectDir, s)
        background(project, { if (archived) chats.unarchive(s); chats.read(spec) }, failed = "Couldn't open the session") { read ->
            if (!selectOpen()) tabs.open(spec, read)
        }
    }

    private const val HISTORY_WIDTH = 440
    private const val HISTORY_ROWS = 8

    /** Only native chats own the transcript IDs offered by the resume and archive browsers. */
    private fun openSessions(chats: Chats): List<Pair<String?, Chat>> =
        chats.all().filter { it.agent.native }.map { it.session.sessionId to it }

    /**
     * Asks for a new worktree's name, turning whitespace and slashes into '-' as they are typed or pasted (see
     * [WorktreeNames.fromTyped]). Null when cancelled.
     */
    private fun askWorktreeName(project: Project, existing: Set<String>): String? {
        val dialog = Messages.InputDialog(
            project,
            "Name for the new worktree (folder .claude/worktrees/<name>, branch worktree-<name>):",
            "New Worktree",
            null,
            WorktreeNames.suggest(existing),
            object : InputValidatorEx {
                override fun getErrorText(inputString: String): String? = WorktreeNames.error(inputString, existing)
                override fun checkInput(inputString: String): Boolean = getErrorText(inputString) == null
                override fun canClose(inputString: String): Boolean = checkInput(inputString)
            },
        )
        (dialog.textField.document as? AbstractDocument)?.documentFilter = WorktreeNameFilter
        dialog.show()
        return dialog.inputString
    }

    /** Rewrites inserted text with [WorktreeNames.fromTyped] before it reaches the name field. */
    private object WorktreeNameFilter : DocumentFilter() {
        override fun insertString(fb: FilterBypass, offset: Int, text: String?, attr: AttributeSet?) =
            super.insertString(fb, offset, text?.let(WorktreeNames::fromTyped), attr)

        override fun replace(fb: FilterBypass, offset: Int, length: Int, text: String?, attrs: AttributeSet?) =
            super.replace(fb, offset, length, text?.let(WorktreeNames::fromTyped), attrs)
    }

    /**
     * A speed-searchable list filtered on [text], drawn with [renderer] (plain [text] rows by default) and finished by
     * [customize]; [onChosen] runs on the EDT after the popup has closed.
     */
    private fun <T> listPopup(
        project: Project,
        title: String,
        items: List<T>,
        text: (T) -> String,
        renderer: ListCellRenderer<in T> = SimpleListCellRenderer.create("") { text(it) },
        customize: IPopupChooserBuilder<T>.() -> Unit = {},
        onChosen: (T) -> Unit,
    ): JBPopup =
        JBPopupFactory.getInstance().createPopupChooserBuilder(items)
            .setTitle(title)
            .setRenderer(renderer)
            .setNamerForFiltering { text(it) }
            .setItemChosenCallback { item -> ApplicationManager.getApplication().invokeLater({ onChosen(item) }, project.disposed) }
            .apply(customize)
            .createPopup()
}
