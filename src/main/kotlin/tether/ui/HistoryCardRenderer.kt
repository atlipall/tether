package tether.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.popup.util.PopupUtil
import com.intellij.ui.components.JBLabel
import com.intellij.ui.popup.list.SelectablePanel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Component
import java.awt.LayoutManager
import javax.swing.BoxLayout
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListCellRenderer

/**
 * Draws the history popup's rows as cards: the session's title with its time on the right, and below it, smaller
 * and muted, the checkout it ran in and whether it is open in a tab. The selection is the popup's own rounded
 * highlight, so the list looks like the IDE's other popups. [time] formats a session's modified time; [openIds] are
 * the sessions open in a tab when the popup was built.
 */
class HistoryCardRenderer(private val time: (Long) -> String, private val openIds: Set<String>) : ListCellRenderer<HistoryRow> {
    override fun getListCellRendererComponent(
        list: JList<out HistoryRow>, value: HistoryRow, index: Int, selected: Boolean, focused: Boolean,
    ): Component {
        val content = when (value) {
            is HistoryRow.Session -> sessionCard(value, selected)
            HistoryRow.Archived -> archivedRow(selected)
        }
        return SelectablePanel.wrap(content, JBUI.CurrentTheme.Popup.BACKGROUND).apply {
            PopupUtil.configListRendererFlexibleHeight(this)
            selectionColor = if (selected) JBUI.CurrentTheme.List.Selection.background(true) else null
            accessibleContext.accessibleName = accessibleName(value)
        }
    }

    private fun sessionCard(row: HistoryRow.Session, selected: Boolean): JPanel {
        val title = JBLabel(row.title).apply { foreground = UIUtil.getListForeground(selected, true) }
        val modified = muted(time(row.summary.modifiedMillis), selected)
        val top = transparent(BorderLayout(JBUI.scale(12), 0)).apply {
            add(title, BorderLayout.CENTER)
            add(modified, BorderLayout.EAST)
        }
        val place = muted(placeText(row), selected).apply {
            icon = if (row.inWorktree) AllIcons.Vcs.Branch else AllIcons.Nodes.Folder
            iconTextGap = JBUI.scale(4)
        }
        return transparent(null).apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(3, 0)
            add(top.apply { alignmentX = Component.LEFT_ALIGNMENT })
            add(place.apply { alignmentX = Component.LEFT_ALIGNMENT; border = JBUI.Borders.emptyTop(2) })
        }
    }

    private fun archivedRow(selected: Boolean): JPanel = transparent(BorderLayout()).apply {
        border = JBUI.Borders.empty(3, 0)
        add(JBLabel(HistoryRow.Archived.TEXT).apply { foreground = UIUtil.getListForeground(selected, true) })
    }

    private fun placeText(row: HistoryRow.Session) =
        (if (row.inWorktree) "Worktree ${row.place}" else "Project") + if (row.summary.id in openIds) " · Open in a tab" else ""

    private fun accessibleName(value: HistoryRow) = when (value) {
        is HistoryRow.Session -> "${value.title}, ${placeText(value)}, ${time(value.summary.modifiedMillis)}"
        HistoryRow.Archived -> HistoryRow.Archived.TEXT
    }

    /** Secondary text: small and muted, or the selection's own text colour on the highlight so it stays legible. */
    private fun muted(text: String, selected: Boolean) = JBLabel(text).apply {
        font = JBFont.small()
        foreground = if (selected) UIUtil.getListForeground(true, true) else UIUtil.getContextHelpForeground()
    }

    private fun transparent(layout: LayoutManager?) = JPanel(layout).apply { isOpaque = false }
}
