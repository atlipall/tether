package tether.skills

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.FileAlreadyExistsException
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readText
import kotlin.io.path.writeText

class SkillFilesTest {
    private val root = createTempDirectory("skill-files")

    @OptIn(ExperimentalPathApi::class)
    @After fun cleanUp() = root.deleteRecursively()

    @Test fun namesMustBeLowercaseHyphenatedWordsNotAlreadyThere() {
        root.resolve("taken").createDirectories()
        assertNull(SkillFiles.problemWith("release-notes", root, SkillScope.PERSONAL))
        assertNull(SkillFiles.problemWith("v2", root, SkillScope.PERSONAL))
        assertEquals("Enter a name.", SkillFiles.problemWith("", root, SkillScope.PERSONAL))
        for (bad in listOf("Upper", "two words", "-lead", "trail-", "dou--ble", "dots.no")) {
            assertTrue(bad, SkillFiles.problemWith(bad, root, SkillScope.PERSONAL)!!.startsWith("Use lowercase"))
        }
        assertEquals("Personal already has a skill named “taken”.", SkillFiles.problemWith("taken", root, SkillScope.PERSONAL))
        assertTrue(SkillFiles.problemWith("a".repeat(SkillFiles.MAX_NAME + 1), root, SkillScope.PERSONAL)!!.startsWith("Use at most"))
    }

    @Test fun createWritesAHeaderTheCatalogReadsBack() {
        val file = SkillFiles.create(root, "release-notes", "Use when: drafting notes\nfrom merged PRs")
        assertEquals(root.resolve("release-notes/SKILL.md"), file)
        assertEquals(SkillHeader("release-notes", "Use when: drafting notes from merged PRs"), SkillHeader.parse(file.readText()))
        assertTrue(file.readText().contains("# Release Notes"))
    }

    @Test fun aPlainDescriptionStaysUnquoted() {
        assertTrue(SkillFiles.template("x", "Plain words.").contains("\ndescription: Plain words.\n"))
    }

    @Test(expected = FileAlreadyExistsException::class) fun createRefusesAnExistingFolder() {
        root.resolve("x").createDirectories()
        SkillFiles.create(root, "x", "d")
    }

    @Test fun copyTakesTheWholeFolder() {
        val source = root.resolve("from/skill").createDirectories()
        source.resolve("SKILL.md").writeText("---\nname: skill\n---\n")
        source.resolve("references").createDirectories().resolve("notes.md").writeText("notes")
        val skill = Skill("skill", "", SkillScope.PROJECT, source.resolve("SKILL.md"))

        val copy = SkillFiles.copy(skill, root.resolve("to").createDirectories())
        assertEquals(root.resolve("to/skill/SKILL.md"), copy)
        assertEquals("notes", root.resolve("to/skill/references/notes.md").readText())
    }

    @Test(expected = FileAlreadyExistsException::class) fun copyRefusesAnExistingFolder() {
        val source = root.resolve("from/skill").createDirectories()
        source.resolve("SKILL.md").writeText("x")
        root.resolve("to/skill").createDirectories()
        SkillFiles.copy(Skill("skill", "", SkillScope.PROJECT, source.resolve("SKILL.md")), root.resolve("to"))
    }
}
