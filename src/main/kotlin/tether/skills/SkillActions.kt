package tether.skills

import tether.ide.TetherTarget
import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.EditorNotifications
import java.awt.Desktop
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.name

/**
 * What the user can do to a skill from the chat's Skills popover or a `SKILL.md`'s banner: make one, copy one to the
 * other scope, reveal it, delete it, or start using it in the chat. Called on the EDT, where the dialogs show; the
 * file work runs on a pooled thread, and the VFS is refreshed before the result is opened or reported back on the EDT.
 */
class SkillActions(private val project: Project, private val catalog: SkillCatalog = SkillCatalog.forUser()) {
    /** Asks for a new skill's name, description and scope, writes it for [checkout] and opens it. */
    fun create(checkout: Path) {
        val dialog = NewSkillDialog(project) { scope -> catalog.dirFor(scope, checkout) }
        if (!dialog.showAndGet()) return
        val dir = catalog.dirFor(dialog.scope, checkout) ?: return
        inBackground("Couldn't create the skill", onDone = ::open) {
            SkillFiles.create(dir, dialog.skillName, dialog.description)
        }
    }

    /** Copies [skill] to the other editable scope for [checkout] and opens the copy, or says why it can't. */
    fun copyToOther(skill: Skill, checkout: Path) {
        val scope = skill.scope.other ?: return
        val dir = catalog.dirFor(scope, checkout) ?: return
        inBackground("Couldn't copy the skill", onDone = ::open) {
            try {
                SkillFiles.copy(skill, dir)
            } catch (e: FileAlreadyExistsException) {
                throw IOException("${scope.label} already has a skill folder named “${skill.dir.name}”.", e)
            }
        }
    }

    /**
     * Deletes [skill]'s folder once the user confirms: to the trash when the system has one, for good otherwise, as the
     * question says.
     */
    fun delete(skill: Skill) {
        if (!skill.scope.editable) return
        val trash = canTrash()
        val confirmed = Messages.showYesNoDialog(
            project,
            "The “${skill.name}” folder and everything in it " + if (trash) "is moved to the trash." else "is deleted. This can't be undone.",
            "Delete ${skill.name}?",
            if (trash) "Move to Trash" else "Delete",
            Messages.getCancelButton(),
            Messages.getWarningIcon(),
        ) == Messages.YES
        if (!confirmed) return
        inBackground("Couldn't delete the skill", onDone = {}) {
            removeFolder(skill.dir, trash)
            skill.dir.parent
        }
    }

    /** Shows [skill]'s folder in the system's file manager. */
    fun reveal(skill: Skill) = RevealFileAction.openDirectory(skill.dir)

    /** Puts `/name ` in the selected chat's message box, opening the Tether window if needed. */
    fun tryInChat(skill: Skill) = TetherTarget.withChat(project) { it.insert("/${skill.name} ") }

    private fun open(file: VirtualFile) = OpenFileDescriptor(project, file).navigate(true)

    /**
     * Runs [work] on a pooled thread and refreshes the path it returns in the VFS, then on the EDT hands that file to
     * [onDone], or shows the failure under [title].
     */
    private fun inBackground(title: String, onDone: (VirtualFile) -> Unit, work: () -> Path) {
        val application = ApplicationManager.getApplication()
        application.executeOnPooledThread {
            val outcome = try {
                Result.success(refreshed(work()))
            } catch (e: IOException) {
                Result.failure(e)
            }
            application.invokeLater({
                outcome.onSuccess { file -> file?.let(onDone) }
                    .onFailure { Messages.showErrorDialog(project, it.message ?: it.toString(), title) }
                EditorNotifications.getInstance(project).updateAllNotifications()
            }, project.disposed)
        }
    }

    companion object {
        /** [path] as the VFS sees it after refreshing it and everything under it, so a deleted child goes too. */
        private fun refreshed(path: Path): VirtualFile? =
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)?.also { VfsUtil.markDirtyAndRefresh(false, true, true, it) }

        /** The label of the item that shows a skill's folder, named for this system's file manager. */
        val revealLabel: String get() = "Reveal in ${RevealFileAction.getFileManagerName()}"

        private fun canTrash(): Boolean =
            Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH)

        @OptIn(ExperimentalPathApi::class)
        private fun removeFolder(dir: Path, trash: Boolean) {
            if (!trash) return dir.deleteRecursively()
            if (!Desktop.getDesktop().moveToTrash(dir.toFile())) throw IOException("The system refused to move it to the trash.")
        }
    }
}
