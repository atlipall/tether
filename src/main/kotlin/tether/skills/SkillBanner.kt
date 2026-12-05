package tether.skills

import tether.session.Chats
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.EditorNotificationProvider
import java.nio.file.Path
import java.util.function.Function
import javax.swing.JComponent

/**
 * The banner over a skill's `SKILL.md`: says it is a Claude skill and where it lives, and offers Try in Chat, and for
 * the user's own skills Copy to the other scope and Delete. A skill with no description gets a warning banner
 * instead, as Claude can't tell when to use it. A plugin's skill says edits are lost when the plugin updates.
 */
class SkillBanner : EditorNotificationProvider {
    override fun collectNotificationData(project: Project, file: VirtualFile): Function<in FileEditor, out JComponent?>? {
        if (file.name != SkillCatalog.SKILL_FILE || !file.isInLocalFileSystem) return null
        val text = FileDocumentManager.getInstance().getCachedDocument(file)?.text ?: String(file.contentsToByteArray(), file.charset)
        val checkout = Path.of(Chats.getInstance(project).projectDir)
        val skill = SkillCatalog.forUser().skillAt(file.toNioPath(), text, checkout) ?: return null
        return Function { editor -> panel(editor, SkillActions(project), skill, checkout) }
    }

    private fun panel(editor: FileEditor, actions: SkillActions, skill: Skill, checkout: Path): EditorNotificationPanel {
        val status = if (skill.description.isBlank()) EditorNotificationPanel.Status.Warning else EditorNotificationPanel.Status.Info
        return EditorNotificationPanel(editor, status).apply {
            text = message(skill)
            createActionLabel("Try in Chat") { actions.tryInChat(skill) }
            skill.scope.other?.let { other -> createActionLabel("Copy to ${other.label}") { actions.copyToOther(skill, checkout) } }
            if (skill.scope.editable) createActionLabel("Delete…") { actions.delete(skill) }
        }
    }

    private fun message(skill: Skill): String = when {
        skill.description.isBlank() -> "This skill has no description, so Claude won't know when to use it. Add one to the frontmatter."
        skill.scope == SkillScope.PLUGIN -> "Claude skill /${skill.name} from a plugin. Changes here are lost when the plugin updates."
        skill.shadowed -> "Claude skill /${skill.name} · ${skill.scope.label}. A personal skill with the same name is used instead."
        else -> "Claude skill /${skill.name} · ${skill.scope.label}"
    }
}
