package tether.skills

import tether.cli.arr
import tether.cli.bool
import tether.cli.obj
import tether.cli.parseJsonObject
import tether.cli.str
import tether.session.SessionStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * Finds the skills Claude Code would load for a checkout: the checkout's `.claude/skills`, the user's own `skills`,
 * and the `skills` folder of each plugin the user's or the checkout's settings enable. Reads the disk on every call,
 * so a skill made or deleted since shows at once; call it off the EDT.
 *
 * @param claudeDir Claude Code's own folder (see [SessionStore.claudeConfigDir]), which holds the user's skills,
 *   plugins and settings.
 */
class SkillCatalog(claudeDir: Path) {
    private val claudeDir = claudeDir.normalize()

    /** Every skill [checkout] sees, by scope and then name; a project skill a personal one shadows is marked. */
    fun list(checkout: Path): List<Skill> {
        val personal = skillsIn(personalDir(), SkillScope.PERSONAL)
        val personalNames = personal.mapTo(HashSet()) { it.name }
        val project = skillsIn(projectDir(checkout), SkillScope.PROJECT).map { it.copy(shadowed = it.name in personalNames) }
        return project + personal + enabledPluginRoots(checkout).flatMap { root ->
            skillsIn(root.resolve(SKILLS), SkillScope.PLUGIN, pluginName(root) + ":")
        }
    }

    /** Where [scope]'s skills are made for [checkout]; null for [SkillScope.PLUGIN], which Tether doesn't write to. */
    fun dirFor(scope: SkillScope, checkout: Path): Path? = when (scope) {
        SkillScope.PROJECT -> projectDir(checkout)
        SkillScope.PERSONAL -> personalDir()
        SkillScope.PLUGIN -> null
    }

    /**
     * The skill [file] is, when it is a `SKILL.md` Claude loads in [checkout]: in some checkout's `.claude/skills`, the
     * user's own `skills`, or a plugin enabled for [checkout]. Its header is read from [text] (the editor's copy when
     * it has unsaved changes); a project skill is marked shadowed as in [list]. Null for any other file.
     */
    fun skillAt(file: Path, text: String, checkout: Path): Skill? {
        val skillMd = file.normalize()
        if (skillMd.name != SKILL_FILE) return null
        val skillsDir = skillMd.parent?.parent?.takeIf { it.name == SKILLS } ?: return null
        val pluginRoot = skillsDir.parent?.takeIf { it in enabledPluginRoots(checkout) }
        return when {
            skillsDir == personalDir() -> skill(skillMd, text, SkillScope.PERSONAL)
            pluginRoot != null -> skill(skillMd, text, SkillScope.PLUGIN, pluginName(pluginRoot) + ":")
            skillMd.startsWith(claudeDir) -> null
            skillsDir.parent?.name == CLAUDE -> skill(skillMd, text, SkillScope.PROJECT).let { it.copy(shadowed = it.name in personalNames()) }
            else -> null
        }
    }

    private fun personalDir(): Path = claudeDir.resolve(SKILLS)

    private fun personalNames(): Set<String> = skillsIn(personalDir(), SkillScope.PERSONAL).mapTo(HashSet()) { it.name }

    private fun projectDir(checkout: Path): Path = checkout.resolve(CLAUDE).resolve(SKILLS)

    /** The skills in the folders of [dir], by name: each folder with a `SKILL.md` is one. */
    private fun skillsIn(dir: Path, scope: SkillScope, prefix: String = ""): List<Skill> =
        subfolders(dir).mapNotNull { folder ->
            val file = folder.resolve(SKILL_FILE)
            read(file)?.let { skill(file, it, scope, prefix) }
        }.sortedBy { it.name }

    /** A skill named by its header, or by its folder when the header gives no name, as Claude Code names it. */
    private fun skill(file: Path, text: String, scope: SkillScope, prefix: String = ""): Skill {
        val header = SkillHeader.parse(text)
        return Skill(prefix + (header.name ?: file.parent.name), header.description.orEmpty(), scope, file)
    }

    /** The install folders of the plugins enabled for [checkout], in plugin id order. */
    private fun enabledPluginRoots(checkout: Path): List<Path> {
        val installed = readJson(claudeDir.resolve("plugins").resolve("installed_plugins.json"))?.obj("plugins") ?: return emptyList()
        val enabled = enabledPlugins(checkout)
        return installed.keys.filter { enabled[it] == true }.sorted().mapNotNull { installPath(installed.arr(it), checkout) }
    }

    /**
     * Which plugins are on, by `name@marketplace`: the user's settings, then the checkout's shared and local ones,
     * each later file overriding the earlier.
     */
    private fun enabledPlugins(checkout: Path): Map<String, Boolean> {
        val files = listOf(
            claudeDir.resolve("settings.json"),
            checkout.resolve(CLAUDE).resolve("settings.json"),
            checkout.resolve(CLAUDE).resolve("settings.local.json"),
        )
        val enabled = HashMap<String, Boolean>()
        for (file in files) {
            val section = readJson(file)?.obj("enabledPlugins") ?: continue
            for (key in section.keys) section.bool(key)?.let { enabled[key] = it }
        }
        return enabled
    }

    /** The folder a plugin is installed in for [checkout]: its install for this project if it has one, else the user's. */
    private fun installPath(installs: JsonArray?, checkout: Path): Path? {
        val entries = installs.orEmpty().filterIsInstance<JsonObject>()
        val project = checkout.normalize()
        val chosen = entries.firstOrNull { it.str("projectPath")?.let { path -> Path.of(path).normalize() } == project }
            ?: entries.firstOrNull { it.str("scope") == "user" }
            ?: entries.firstOrNull()
        return chosen?.str("installPath")?.let { Path.of(it).normalize() }?.takeIf { it.isDirectory() }
    }

    /**
     * The plugin's name, which prefixes its skills' names: from its `.claude-plugin/plugin.json`, else its folder in
     * the plugin cache (`cache/<marketplace>/<plugin>/<version>`).
     */
    private fun pluginName(root: Path): String =
        readJson(root.resolve(".claude-plugin").resolve("plugin.json"))?.str("name")?.takeIf { it.isNotBlank() }
            ?: root.parent?.takeIf { it.parent?.parent?.name == "cache" }?.name
            ?: root.name

    private fun subfolders(dir: Path): List<Path> =
        try {
            if (!dir.isDirectory()) emptyList() else Files.list(dir).use { files -> files.filter { it.isDirectory() }.toList() }
        } catch (e: IOException) {
            emptyList()
        }

    private fun read(file: Path): String? =
        try { if (file.isRegularFile()) file.readText() else null } catch (e: IOException) { null }

    private fun readJson(file: Path): JsonObject? = read(file)?.let(::parseJsonObject)

    companion object {
        const val SKILL_FILE = "SKILL.md"
        private const val SKILLS = "skills"
        private const val CLAUDE = ".claude"

        /** The catalog for the user running the IDE, honouring `CLAUDE_CONFIG_DIR`. */
        fun forUser(): SkillCatalog = SkillCatalog(SessionStore.claudeConfigDir().toPath())
    }
}
