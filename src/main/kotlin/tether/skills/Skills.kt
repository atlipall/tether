package tether.skills

import java.nio.file.Path

/**
 * Where a skill lives, which decides who sees it and whether Tether may change it. The order is the popover's: the
 * chat's checkout first, then the user's own, then the ones plugins bring.
 */
enum class SkillScope(val id: String, val label: String) {
    /** `.claude/skills/` in the chat's checkout, shared with everyone who works on the project. */
    PROJECT("project", "This project"),

    /** `~/.claude/skills/`, the user's own in every project. */
    PERSONAL("personal", "Personal"),

    /** A skill an enabled plugin ships; read-only, as the plugin's next update replaces it. */
    PLUGIN("plugin", "Plugin");

    /** Whether Tether may create, copy into or delete skills here. */
    val editable: Boolean get() = this != PLUGIN

    /** The other editable scope, which Copy to… copies to; null for [PLUGIN]. */
    val other: SkillScope? get() = when (this) {
        PROJECT -> PERSONAL
        PERSONAL -> PROJECT
        PLUGIN -> null
    }
}

/**
 * A skill Claude can use: [name] is what the user types after `/` (for a plugin's, `plugin:skill`), [file] its
 * `SKILL.md`. [shadowed] is set on a project skill whose name a personal skill also has, as the personal one wins.
 */
data class Skill(
    val name: String,
    val description: String,
    val scope: SkillScope,
    val file: Path,
    val shadowed: Boolean = false,
) {
    /** The skill's folder, which holds its `SKILL.md` and any files it refers to. */
    val dir: Path get() = file.parent
}

/** The `name` and `description` a `SKILL.md` declares in its frontmatter; either is null when it doesn't. */
data class SkillHeader(val name: String?, val description: String?) {
    companion object {
        private const val FENCE = "---"
        private val KEY = Regex("^([A-Za-z][\\w-]*):(.*)$")
        private val BLOCK_SCALAR = Regex("^[|>][+-]?$")

        /**
         * Reads the frontmatter between the `---` lines at the top of [text]. Handles what skills use: plain, quoted and
         * block (`|`, `>`) scalars, and plain values continued on indented lines. Text with no frontmatter has neither.
         */
        fun parse(text: String): SkillHeader {
            val lines = text.removePrefix("﻿").lines()
            if (lines.firstOrNull()?.trim() != FENCE) return SkillHeader(null, null)
            val end = lines.drop(1).indexOfFirst { it.trim() == FENCE }.takeIf { it >= 0 } ?: return SkillHeader(null, null)
            val values = topLevelValues(lines.subList(1, end + 1))
            return SkillHeader(values["name"]?.takeIf { it.isNotBlank() }, values["description"]?.takeIf { it.isNotBlank() })
        }

        /** Each top-level key's value, its continuation lines folded in. */
        private fun topLevelValues(lines: List<String>): Map<String, String> {
            val values = LinkedHashMap<String, String>()
            var i = 0
            while (i < lines.size) {
                val match = KEY.find(lines[i])
                i++
                if (match == null) continue
                val continuation = lines.drop(i).takeWhile { it.isBlank() || it.first().isWhitespace() }
                i += continuation.size
                values[match.groupValues[1]] = scalar(match.groupValues[2].trim(), continuation)
            }
            return values
        }

        /** The value written as [first] on the key's line followed by the indented [rest]. */
        private fun scalar(first: String, rest: List<String>): String = when {
            BLOCK_SCALAR.matches(first) -> block(first.startsWith("|"), rest)
            first.startsWith("\"") -> doubleQuoted(fold(listOf(first) + rest.map { it.trim() }))
            first.startsWith("'") -> singleQuoted(fold(listOf(first) + rest.map { it.trim() }))
            else -> fold(listOf(first) + rest.map { it.trim() })
        }

        /**
         * A `|` block keeps its lines, indented relative to its least-indented line; a `>` block joins them with
         * spaces, keeping a blank line as a paragraph break.
         */
        private fun block(literal: Boolean, lines: List<String>): String {
            val indent = lines.filter { it.isNotBlank() }.minOfOrNull { line -> line.takeWhile(Char::isWhitespace).length } ?: 0
            val body = lines.map { it.drop(indent).trimEnd() }.dropLastWhile { it.isEmpty() }
            if (literal) return body.joinToString("\n")
            return body.joinToString("\n").split("\n\n").joinToString("\n") { paragraph -> fold(paragraph.lines()) }
        }

        private fun fold(lines: List<String>): String = lines.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")

        /** The text between the quotes of a `'…'` value, `''` standing for one quote; anything after them is ignored. */
        private fun singleQuoted(text: String): String {
            val out = StringBuilder()
            var i = 1
            while (i < text.length) {
                val c = text[i]
                if (c == '\'' && text.getOrNull(i + 1) == '\'') { out.append('\''); i += 2; continue }
                if (c == '\'') break
                out.append(c)
                i++
            }
            return out.toString()
        }

        /** The text between the quotes of a `"…"` value with its backslash escapes undone; anything after them is ignored. */
        private fun doubleQuoted(text: String): String {
            val out = StringBuilder()
            var i = 1
            while (i < text.length) {
                val c = text[i]
                if (c == '"') break
                if (c != '\\' || i + 1 >= text.length) { out.append(c); i++; continue }
                val escape = text[i + 1]
                i += 2
                when (escape) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    'u' -> text.substring(i, minOf(i + 4, text.length)).toIntOrNull(16)?.let { out.append(it.toChar()); i += 4 }
                    else -> out.append(escape)
                }
            }
            return out.toString()
        }
    }
}

/** What the Skills popover's ⋯ menu can ask the IDE to do to a skill, by the [id] the page sends. */
enum class SkillAction(val id: String) {
    REVEAL("reveal"),
    COPY_PATH("copyPath"),
    COPY_TO_OTHER("copyTo"),
    DELETE("delete");

    companion object {
        /** The action [id] names; null for one the page shouldn't have sent. */
        fun of(id: String?): SkillAction? = entries.firstOrNull { it.id == id }
    }
}
