package tether.skills

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.relativeTo
import kotlin.io.path.writeText

/** Makes and copies skill folders on disk. Plain file work with no IDE in it, so callers refresh the VFS after. */
object SkillFiles {
    /** How long a skill name may be; Claude Code allows no more. */
    const val MAX_NAME = 64

    private val NAME = Regex("^[a-z0-9]+(-[a-z0-9]+)*$")

    /**
     * Why [name] can't name a new skill in [dir], or null when it can: it must be lowercase words of letters and
     * digits joined by single hyphens, at most [MAX_NAME] characters, and not already a folder in [scope]'s [dir].
     */
    fun problemWith(name: String, dir: Path, scope: SkillScope): String? = when {
        name.isEmpty() -> "Enter a name."
        name.length > MAX_NAME -> "Use at most $MAX_NAME characters."
        !NAME.matches(name) -> "Use lowercase letters, digits and single hyphens between words."
        dir.resolve(name).exists() -> "${scope.label} already has a skill named “$name”."
        else -> null
    }

    /**
     * Writes a new skill [name] in [dir], its frontmatter holding [name] and [description] (made one line) and its body
     * a heading to start from. Returns its `SKILL.md`.
     *
     * @throws java.nio.file.FileAlreadyExistsException when [dir] already has a folder [name].
     * @throws IOException when the folder can't be written.
     */
    fun create(dir: Path, name: String, description: String): Path {
        val folder = dir.createDirectories().resolve(name).createDirectory()
        val file = folder.resolve(SkillCatalog.SKILL_FILE)
        file.writeText(template(name, description))
        return file
    }

    /** The text of a new `SKILL.md`. */
    fun template(name: String, description: String): String = buildString {
        appendLine("---")
        appendLine("name: $name")
        appendLine("description: ${yamlScalar(description.lines().joinToString(" ") { it.trim() }.trim())}")
        appendLine("---")
        appendLine()
        appendLine("# ${title(name)}")
        appendLine()
        appendLine("What Claude should do when it uses this skill, step by step.")
    }

    /**
     * Copies [skill]'s whole folder into [dir], under the same folder name. Returns the copy's `SKILL.md`.
     *
     * @throws java.nio.file.FileAlreadyExistsException when [dir] already has a folder of that name.
     * @throws IOException when the copy fails.
     */
    fun copy(skill: Skill, dir: Path): Path {
        val source = skill.dir
        val target = dir.createDirectories().resolve(source.fileName.toString()).createDirectory()
        Files.walk(source).use { paths ->
            for (path in paths.toList().drop(1)) {
                val to = target.resolve(path.relativeTo(source).toString())
                if (path.isDirectory()) to.createDirectories() else Files.copy(path, to, StandardCopyOption.COPY_ATTRIBUTES)
            }
        }
        return target.resolve(SkillCatalog.SKILL_FILE)
    }

    /** "Release Notes" for `release-notes`. */
    private fun title(name: String): String = name.split('-').joinToString(" ") { it.replaceFirstChar(Char::uppercase) }

    /** [text] as a YAML value: plain when YAML reads it back as written, double-quoted otherwise. */
    private fun yamlScalar(text: String): String {
        val plain = text.isNotEmpty() && text.first() !in "!&*[]{}|>'\"%@`#,?:-" && ": " !in text && " #" !in text && !text.endsWith(":")
        return if (plain) text else "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }
}
