package tether.context

/**
 * The `[IDE] ` notes (edits, context, attached files) that go before a message's own text, so a transcript, whether
 * Claude's or an ACP agent's replay, can show the message without them.
 */
object IdeNotes {
    private const val PREFIX = "[IDE] "

    /**
     * [text] without its leading notes, adding the paths an [AttachedFiles] note names to [attached]; null when only
     * notes remain.
     */
    fun strip(text: String, attached: MutableList<String> = ArrayList()): String? {
        var rest = text
        while (rest.startsWith(PREFIX)) {
            AttachedFiles.paths(rest)?.let(attached::addAll)
            rest = rest.substringAfter("\n\n", "")
        }
        return rest.takeIf { it.isNotBlank() }
    }
}
