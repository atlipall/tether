package tether.skills

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText

class SkillCatalogTest {
    private val root = createTempDirectory("skills")
    private val home = root.resolve("home").createDirectories()
    private val checkout = root.resolve("repo").createDirectories()
    private val catalog = SkillCatalog(home.resolve(".claude"))

    @OptIn(ExperimentalPathApi::class)
    @After fun cleanUp() = root.deleteRecursively()

    private fun skill(dir: Path, folder: String, header: String = "name: $folder\ndescription: About $folder"): Path {
        val file = dir.resolve(folder).createDirectories().resolve("SKILL.md")
        file.writeText("---\n$header\n---\n\n# $folder\n")
        return file
    }

    private val projectSkills get() = checkout.resolve(".claude/skills")
    private val personalSkills get() = home.resolve(".claude/skills")

    private fun plugin(id: String, installPath: Path, enabled: Boolean, pluginJsonName: String? = null) {
        val plugins = home.resolve(".claude/plugins").createDirectories()
        plugins.resolve("installed_plugins.json").writeText(
            """{"version":2,"plugins":{"$id":[{"scope":"user","installPath":"$installPath"}]}}""",
        )
        home.resolve(".claude/settings.json").writeText("""{"enabledPlugins":{"$id":$enabled}}""")
        pluginJsonName?.let { installPath.resolve(".claude-plugin").createDirectories().resolve("plugin.json").writeText("""{"name":"$it"}""") }
    }

    @Test fun listsProjectThenPersonalSkillsEachByName() {
        skill(projectSkills, "zeta")
        skill(projectSkills, "alpha")
        skill(personalSkills, "mine")
        val listed = catalog.list(checkout)
        assertEquals(listOf("alpha", "zeta", "mine"), listed.map { it.name })
        assertEquals(listOf(SkillScope.PROJECT, SkillScope.PROJECT, SkillScope.PERSONAL), listed.map { it.scope })
        assertEquals("About alpha", listed.first().description)
    }

    @Test fun aFolderWithoutSkillMdIsNoSkillAndAMissingNameIsTheFolders() {
        projectSkills.resolve("empty").createDirectories()
        skill(projectSkills, "unnamed", header = "description: No name here")
        assertEquals(listOf("unnamed"), catalog.list(checkout).map { it.name })
    }

    @Test fun aProjectSkillWithAPersonalSkillsNameIsShadowed() {
        skill(projectSkills, "simplify")
        skill(projectSkills, "other")
        skill(personalSkills, "simplify")
        val listed = catalog.list(checkout)
        assertTrue(listed.single { it.scope == SkillScope.PROJECT && it.name == "simplify" }.shadowed)
        assertFalse(listed.single { it.name == "other" }.shadowed)
        assertFalse(listed.single { it.scope == SkillScope.PERSONAL }.shadowed)
    }

    @Test fun enabledPluginsSkillsArePrefixedWithThePluginsName() {
        val install = root.resolve("cache/market/superpowers/1.0").createDirectories()
        skill(install.resolve("skills"), "brainstorming")
        plugin("superpowers@market", install, enabled = true)
        val listed = catalog.list(checkout)
        assertEquals(listOf("superpowers:brainstorming"), listed.map { it.name })
        assertEquals(SkillScope.PLUGIN, listed.single().scope)
    }

    @Test fun aPluginJsonNameWinsOverTheCacheFolder() {
        val install = root.resolve("cache/market/folder-name/1.0").createDirectories()
        skill(install.resolve("skills"), "x")
        plugin("folder-name@market", install, enabled = true, pluginJsonName = "real-name")
        assertEquals(listOf("real-name:x"), catalog.list(checkout).map { it.name })
    }

    @Test fun aDisabledPluginOrOneTheCheckoutTurnsOffShowsNoSkills() {
        val install = root.resolve("cache/market/p/1.0").createDirectories()
        skill(install.resolve("skills"), "x")
        plugin("p@market", install, enabled = false)
        assertEquals(emptyList<String>(), catalog.list(checkout).map { it.name })

        plugin("p@market", install, enabled = true)
        checkout.resolve(".claude").createDirectories().resolve("settings.local.json").writeText("""{"enabledPlugins":{"p@market":false}}""")
        assertEquals(emptyList<String>(), catalog.list(checkout).map { it.name })
    }

    private fun skillAt(file: Path) = catalog.skillAt(file, file.toFile().readText(), checkout)

    @Test fun skillAtKnowsEachScopeAndNothingElse() {
        val project = skill(projectSkills, "proj")
        val personal = skill(personalSkills, "pers")
        val install = home.resolve(".claude/plugins/cache/market/plug/1.0").createDirectories()
        val plugged = skill(install.resolve("skills"), "s")
        plugin("plug@market", install, enabled = true)

        assertEquals(SkillScope.PROJECT, skillAt(project)?.scope)
        assertEquals(SkillScope.PERSONAL, skillAt(personal)?.scope)
        assertEquals("plug:s", skillAt(plugged)?.name)
        assertEquals(SkillScope.PLUGIN, skillAt(plugged)?.scope)

        val stray = root.resolve("notes/skills/x").createDirectories().resolve("SKILL.md").apply { writeText("---\nname: x\n---\n") }
        assertNull(skillAt(stray))
        assertNull(catalog.skillAt(project.resolveSibling("README.md"), "", checkout))
    }

    @Test fun skillAtIgnoresPluginSkillsClaudeDoesNotLoad() {
        val install = home.resolve(".claude/plugins/cache/market/plug/1.0").createDirectories()
        val plugged = skill(install.resolve("skills"), "s")
        plugin("plug@market", install, enabled = false)
        assertNull(skillAt(plugged))

        val marketplaceCopy = skill(home.resolve(".claude/plugins/marketplaces/market/plug/skills"), "s")
        assertNull(skillAt(marketplaceCopy))
    }

    @Test fun skillAtReadsTheTextItIsGivenAndMarksShadowing() {
        val file = skill(projectSkills, "proj")
        assertEquals("", catalog.skillAt(file, "---\nname: proj\n---\n", checkout)?.description)
        skill(personalSkills, "proj")
        assertTrue(skillAt(file)!!.shadowed)
    }
}
