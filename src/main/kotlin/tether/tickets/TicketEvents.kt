package tether.tickets

import tether.session.ChatItem.TicketEvent
import tether.session.ChatItem.TicketEvent.Source

/**
 * The two texts a ticket change leaves in a transcript, and how each turns back into a log row: `track_ticket`'s reply
 * (this chat's own change) and the `[IDE] Tickets` note (changes made elsewhere). Formatting and parsing live together
 * so they can't drift apart.
 */
object TicketEvents {
    /** How every `track_ticket` reply starts; also lets the transcript reader find its lines cheaply. */
    const val REPLY_MARK = "[Tether] Tracked "

    /** The first line of the hidden note about changes made outside a chat. */
    const val NOTE_HEADER = "[IDE] Tickets changed outside this chat since your last message:"

    private val REPLY = Regex("""^\[Tether] Tracked (.+?) as (.+?)(?: \(PR (.+?)\))?(?: \(subtickets of (\S+)\))?\.$""")
    private val NOTE_LINE = Regex("""^- (\S+): (.+?)(?:, set by the user| in chat '(.*)')(?: \(PR (.+?)\))?$""")

    /** `track_ticket`'s reply: what it tracked, where else those tickets are, and what it couldn't find. */
    fun reply(tracked: List<Ticket>, status: TicketStatus, parentDisplay: String?, alsoIn: List<String>, unknown: List<String>): String = buildList {
        if (tracked.isNotEmpty()) {
            val pr = tracked.singleOrNull()?.pr?.let { " (PR $it)" }.orEmpty()
            val parent = parentDisplay?.let { " (subtickets of $it)" }.orEmpty()
            add("$REPLY_MARK${tracked.joinToString(", ") { it.displayId }} as ${status.label}$pr$parent.")
        }
        alsoIn.forEach { add("Also in $it.") }
        unknown.forEach { add("Tether doesn't know $it yet. Pass the ticket's url, or fetch it with the tracker's tools first.") }
    }.joinToString("\n")

    /** The row a reply stands for; null when it tracked nothing. */
    fun fromReply(id: String, text: String): TicketEvent? {
        val m = REPLY.matchEntire(text.lineSequence().firstOrNull()?.trim().orEmpty()) ?: return null
        val (tickets, status, pr, parent) = m.destructured
        return TicketEvent(id, tickets.split(", "), status, pr.ifEmpty { null }, parent.ifEmpty { null }, Source.OWN)
    }

    /** One line of the note: [ticket]'s new status and who set it ([chatName], or the user). */
    fun noteLine(ticket: Ticket, chatName: String?): String {
        val status = ticket.status?.label ?: "No status"
        val who = if (ticket.changedBy == Ticket.USER) ", set by the user" else " in chat '${chatName ?: "another chat"}'"
        return "- ${ticket.displayId}: $status$who${ticket.pr?.let { " (PR $it)" }.orEmpty()}"
    }

    /** The rows a message's note stands for, ids [idPrefix] + index; empty when [text] holds no ticket note. */
    fun fromNote(idPrefix: String, text: String): List<TicketEvent> {
        val start = text.indexOf(NOTE_HEADER)
        if (start < 0) return emptyList()
        return text.substring(start + NOTE_HEADER.length).lineSequence().drop(1)
            .takeWhile { it.startsWith("- ") }
            .mapNotNull(NOTE_LINE::matchEntire)
            .mapIndexed { i, m ->
                val (display, status, chat, pr) = m.destructured
                val source = if (chat.isEmpty() && m.value.contains(", set by the user")) Source.USER else Source.OTHER
                TicketEvent("$idPrefix$i", listOf(display), status, pr.ifEmpty { null }, null, source, chat.ifEmpty { null })
            }.toList()
    }
}
