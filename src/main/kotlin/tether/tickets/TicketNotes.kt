package tether.tickets

/**
 * The hidden note telling a chat's Claude about changes to its tracked tickets made elsewhere: by another chat, or by
 * the user in a popover (reported to every chat, the one it was made in included). Each chat remembers, as of its
 * previous message, when that message went out and when each of its tickets last changed. A ticket it has tracked
 * since then is reported when someone else changed it after that message; its own `track_ticket` changes are never
 * reported back. [read] gives a session's tracked tickets; [chatName] names the chat holding a session, null when none
 * is open; [clock] gives epoch millis on the same clock as [Ticket.changedAt].
 */
class TicketNotes(private val read: (String) -> List<Ticket>, private val chatName: (String) -> String?, private val clock: () -> Long) {
    /** What a chat knew as of its previous message: when it went out, and each tracked ticket's last change then. */
    private class Baseline(val at: Long, val changedAt: Map<TicketKey, Long?>)

    private val known = HashMap<String, Baseline>()

    /** The note for [session]'s next message, or null; records what it has now seen. Any thread. */
    @Synchronized
    fun note(session: String): String? {
        val tickets = read(session)
        val before = known[session]
        known[session] = Baseline(clock(), tickets.associate { it.key to it.changedAt })
        if (before == null) return null
        val lines = tickets
            .filter { it.changedBy != session && changedSince(it, before) }
            .map { TicketEvents.noteLine(it, it.changedBy?.let(chatName)) }
        return if (lines.isEmpty()) null else (listOf(TicketEvents.NOTE_HEADER) + lines).joinToString("\n")
    }

    /** Whether [ticket] changed after [before]: since it was recorded then, or after that message when it wasn't. */
    private fun changedSince(ticket: Ticket, before: Baseline): Boolean =
        if (ticket.key in before.changedAt) before.changedAt[ticket.key] != ticket.changedAt
        else ticket.changedBy != null && (ticket.changedAt ?: Long.MIN_VALUE) > before.at

    /** [from]'s record now belongs to [to], as when a chat's session id changes after a forked resume. */
    @Synchronized
    fun move(from: String, to: String) {
        known.remove(from)?.let { known[to] = it }
    }

    /** Forgets [session], as when its chat closes. */
    @Synchronized
    fun forget(session: String) {
        known.remove(session)
    }
}
