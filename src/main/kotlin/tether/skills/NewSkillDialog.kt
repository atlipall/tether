package tether.skills

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.rows
import com.intellij.util.ui.UIUtil
import java.nio.file.Path
import javax.swing.ButtonGroup
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * Asks for a new skill's name, description and where to keep it, checking the name as it is typed against the folder
 * [dirFor] gives for the chosen scope. After OK, [skillName], [description] and [scope] hold the answers.
 */
class NewSkillDialog(project: Project, private val dirFor: (SkillScope) -> Path?) : DialogWrapper(project) {
    private val nameField = JBTextField()
    private val descriptionArea = JBTextArea().apply { lineWrap = true; wrapStyleWord = true }
    private val projectButton = JBRadioButton(SkillScope.PROJECT.label, true)
    private val personalButton = JBRadioButton(SkillScope.PERSONAL.label)
    private val pathLabel = JLabel()

    val skillName: String get() = nameField.text.trim()
    val description: String get() = descriptionArea.text.trim()
    val scope: SkillScope get() = if (personalButton.isSelected) SkillScope.PERSONAL else SkillScope.PROJECT

    init {
        title = "New Skill"
        setOKButtonText("Create")
        ButtonGroup().apply { add(projectButton); add(personalButton) }
        nameField.document.addDocumentListener(onChange(::showPath))
        projectButton.addActionListener { showPath() }
        personalButton.addActionListener { showPath() }
        showPath()
        init()
        initValidation()
    }

    override fun createCenterPanel(): JComponent = panel {
        row("Name:") {
            cell(nameField).columns(COLUMNS_LARGE).focused()
                .comment("Lowercase words joined by hyphens. You use it in a chat as /name.")
        }
        row("Description:") {
            scrollCell(descriptionArea).rows(4).align(AlignX.FILL)
                .comment("Claude reads this to decide when to use the skill, so say what it does and when.")
        }
        row("Save in:") { cell(projectButton).comment("Shared with everyone working on this project, in .claude/skills.") }
        row("") { cell(personalButton).comment("Yours, in every project, in ~/.claude/skills.") }
        row("") { cell(pathLabel).applyToComponent { foreground = UIUtil.getContextHelpForeground() } }
    }

    override fun getPreferredFocusedComponent(): JComponent = nameField

    override fun doValidate(): ValidationInfo? {
        val dir = dirFor(scope) ?: return ValidationInfo("Can't save skills there.")
        SkillFiles.problemWith(skillName, dir, scope)?.let { return ValidationInfo(it, nameField) }
        if (description.isEmpty()) return ValidationInfo("Describe what the skill does and when to use it.", descriptionArea)
        return null
    }

    /** Shows the `SKILL.md` the dialog would create. */
    private fun showPath() {
        val dir = dirFor(scope) ?: return
        val home = Path.of(System.getProperty("user.home"))
        val file = dir.resolve(skillName.ifEmpty { "…" }).resolve(SkillCatalog.SKILL_FILE)
        pathLabel.text = if (file.startsWith(home)) "~/" + home.relativize(file) else file.toString()
    }

    private fun onChange(action: () -> Unit) = object : DocumentListener {
        override fun insertUpdate(e: DocumentEvent) = action()
        override fun removeUpdate(e: DocumentEvent) = action()
        override fun changedUpdate(e: DocumentEvent) = action()
    }
}
