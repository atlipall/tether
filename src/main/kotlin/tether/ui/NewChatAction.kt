package tether.ui

import tether.settings.TetherConfigurable
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup

/** The `+` in the Tether title bar: opens a new chat in the project, with the agent last selected. */
class NewChatAction : DumbAwareAction("New Chat", "Start a new chat in this project", AllIcons.General.Add) {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        ChatTabs.find(project)?.newChat()
    }
}

/** Opens a chat in a new or existing git worktree, from a popup. */
class WorktreeChatAction : DumbAwareAction("Chat in Worktree…", "Start a chat in a new or existing git worktree", AllIcons.Vcs.Branch) {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val tabs = ChatTabs.find(project) ?: return
        NewChatPopup.show(project, tabs, placeUnder(e, project))
    }
}

/** The clock in the Tether title bar: past sessions as cards to resume, and from there the archived ones. */
class HistoryAction : DumbAwareAction("Resume a Past Session…", "Resume a past session of this project or its worktrees", AllIcons.Vcs.History) {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val tabs = ChatTabs.find(project) ?: return
        NewChatPopup.showHistory(project, tabs, placeUnder(e, project))
    }
}

/** Shows a popup under the title-bar button that was clicked, or centred when it came from elsewhere (a shortcut). */
private fun placeUnder(e: AnActionEvent, project: Project): (JBPopup) -> Unit {
    val anchor = e.inputEvent?.component
    return { popup -> if (anchor != null && anchor.isShowing) popup.showUnderneathOf(anchor) else popup.showCenteredInCurrentWindow(project) }
}

/** The gear in the Tether title bar, beside the tool window's own options menu: opens Tether's page in Settings. */
class OpenSettingsAction : DumbAwareAction("Tether Settings…", "Open Tether's settings", AllIcons.General.GearPlain) {
    override fun actionPerformed(e: AnActionEvent) {
        ShowSettingsUtil.getInstance().showSettingsDialog(e.project, TetherConfigurable::class.java)
    }
}
