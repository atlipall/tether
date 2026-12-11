package tether.ui

import com.intellij.openapi.util.TextRange
import com.intellij.spellchecker.inspections.PlainTextSplitter

/**
 * Finds the misspelled words in a message typed in the chat's box, the way the IDE's spell checker finds typos in
 * prose. Code is not prose: fenced and inline code, `@` mentions, a leading `/command`, links and paths are skipped.
 */
object MessageSpelling {
    /** Code fences and inline code spans, closed or still being typed. */
    private val CODE = Regex("```[\\s\\S]*?(```|$)|`[^`\\n]*(`|$)")

    /** A word that names something rather than says something: a mention, link, path, file name or `snake_case`. */
    private val NAME_LIKE = Regex("""@\S*|\S*(://|[/\\_]|\w\.\w)\S*""")

    /** A slash command at the very start of the message. */
    private val COMMAND = Regex("""^\s*/\S*""")

    /**
     * The ranges of [text] that hold misspelled words, in order, as [isTypo] judges each word the IDE's plain-text
     * splitter finds in the parts of [text] that are prose (see [proseRanges]).
     */
    fun typos(text: String, isTypo: (String) -> Boolean): List<TextRange> {
        val found = mutableListOf<TextRange>()
        for (range in proseRanges(text)) {
            PlainTextSplitter.getInstance().split(text, range) { word ->
                if (isTypo(word.substring(text))) found += word
            }
        }
        return found
    }

    /** The parts of [text] left once code, names and a leading command are taken out, in order. */
    fun proseRanges(text: String): List<TextRange> {
        val skipped = (CODE.findAll(text) + NAME_LIKE.findAll(text) + COMMAND.findAll(text))
            .map { it.range }
            .sortedBy { it.first }
        val prose = mutableListOf<TextRange>()
        var from = 0
        for (skip in skipped) {
            if (skip.first > from) prose += TextRange(from, skip.first)
            from = maxOf(from, skip.last + 1)
        }
        if (from < text.length) prose += TextRange(from, text.length)
        return prose
    }
}
