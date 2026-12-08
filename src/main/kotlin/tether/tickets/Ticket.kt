package tether.tickets

/** Where a ticket stands in Tether, as Claude or the user set it; separate from the tracker's own status. */
enum class TicketStatus(val label: String) {
    WORKING("Working"), NEEDS_YOU("Needs you"), IN_REVIEW("In review"), BLOCKED("Blocked"), QUEUED("Queued"), DONE("Done");

    /** How the page and the stored state spell it. */
    val id: String get() = name.lowercase()

    companion object {
        /** [text] as a status, by label or name, ignoring case and anything but letters; null for any other text. */
        fun parse(text: String): TicketStatus? {
            val wanted = letters(text)
            return entries.firstOrNull { letters(it.label) == wanted || letters(it.name) == wanted }
        }

        private fun letters(text: String) = text.lowercase().filter(Char::isLetter)
    }
}

/** A ticket's identity: the [tracker] it lives in and its [id] there. Written `tracker:id`. */
data class TicketKey(val tracker: String, val id: String) {
    override fun toString() = "$tracker:$id"

    companion object {
        /** The key [text] writes as `tracker:id`; null when it isn't one. */
        fun parse(text: String): TicketKey? {
            val parts = text.split(":", limit = 2)
            return if (parts.size == 2 && parts.all(String::isNotBlank)) TicketKey(parts[0], parts[1]) else null
        }
    }
}

/** A ticket as one tool result showed it. A subticket nested in its parent may have no [url]. */
data class Spotted(
    val key: TicketKey,
    val title: String,
    val url: String?,
    val displayId: String,
    val trackerStatus: String?,
    val parent: TicketKey?,
)

/** A subagent Claude handed a ticket to: the Agent call named [name] (its description) in the chat with [session]. */
data class AgentLink(val session: String, val name: String)

/**
 * What Tether knows of a ticket. [title] is null for a bare record made from a url that no tool result has filled in
 * yet. [status], [step] and [pr] are Tether's, set by `track_ticket` or the popover; [trackerStatus] is the tracker's,
 * from tool results. [changedAt] and [changedBy] record the last status change: a Claude session id or [USER].
 * [agents] are the subagents Claude said work on it, oldest first.
 */
data class Ticket(
    val key: TicketKey,
    val title: String?,
    val url: String?,
    val displayId: String,
    val status: TicketStatus? = null,
    val step: String? = null,
    val trackerStatus: String? = null,
    val pr: String? = null,
    val parent: TicketKey? = null,
    val changedAt: Long? = null,
    val changedBy: String? = null,
    val agents: List<AgentLink> = emptyList(),
) {
    companion object {
        /** [changedBy] for a change the user made in the popover. */
        const val USER = "user"
    }
}
