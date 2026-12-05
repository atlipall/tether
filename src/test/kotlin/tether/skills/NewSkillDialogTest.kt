package tether.skills

import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlin.io.path.createTempDirectory

class NewSkillDialogTest : BasePlatformTestCase() {
    fun testTheDialogBuildsStartsOnThisProjectAndAsksForAName() {
        val dir = createTempDirectory("new-skill")
        val dialog = NewSkillDialog(project) { dir }
        try {
            assertEquals(SkillScope.PROJECT, dialog.scope)
            val validate = NewSkillDialog::class.java.getDeclaredMethod("doValidate").apply { isAccessible = true }
            assertEquals("Enter a name.", (validate.invoke(dialog) as ValidationInfo).message)
        } finally {
            Disposer.dispose(dialog.disposable)
        }
    }
}
