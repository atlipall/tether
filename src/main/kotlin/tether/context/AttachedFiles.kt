package tether.context

/**
 * The note that tells the agent which files and folders the user attached to a message. Only their paths go out: the
 * agent reads what it needs from disk, so a large log or PDF costs nothing until it is read. Like the other `[IDE]`
 * notes it comes before the message text and is hidden when a transcript is shown again; [paths] recovers the
 * attachments from it so the message still lists them.
 */
object AttachedFiles {
    private const val OPENING = "[IDE] The user attached these to the message (read them as needed): "

    /** A path wrapped in backticks, as [note] writes each one. */
    private val QUOTED = Regex("`([^`]+)`")

    /** A character that can't sit inside a note's backtick span: a backtick, or any control or line-breaking character. */
    private val UNQUOTABLE = Regex("[`\\p{Cc}\\p{Zl}\\p{Zp}]")

    /** Whether [path] can be written into a note exactly as it is, so the agent gets the right file. */
    fun canQuote(path: String): Boolean = path.isNotEmpty() && !UNQUOTABLE.containsMatchIn(path)

    /** The note naming [paths], or null when there are none. Every path must pass [canQuote]. */
    fun note(paths: List<String>): String? {
        if (paths.isEmpty()) return null
        require(paths.all(::canQuote)) { "A path can't be quoted in the note" }
        return OPENING + paths.joinToString(", ") { "`$it`" } + "."
    }

    /** The paths a [note] names, or null when [text] is not such a note. */
    fun paths(text: String): List<String>? {
        if (!text.startsWith(OPENING)) return null
        return QUOTED.findAll(text.substringBefore('\n')).map { it.groupValues[1] }.toList()
    }
}
