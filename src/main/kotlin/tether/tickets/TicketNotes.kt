package tether.tickets

/**
 * The hidden note telling a chat's Claude about changes to its tracked tickets made elsewhere: by another chat, or by
 * the user in a popover (reported to every chat, the one it was made in included). Each chat remembers when each of
 * its tickets last changed as of its previous message; its own `track_ticket` changes are never reported back.
 * [read] gives a session's tracked tickets; [chatName] names the chat holding a session, null when none is open.
 */
class TicketNotes(private val read: (String) -> List<Ticket>, private val chatName: (String) -> String?) {
    private val known = HashMap<String, Map<TicketKey, Long?>>()

    /** The note for [session]'s next message, or null; records what it has now seen. Any thread. */
    @Synchronized
    fun note(session: String): String? {
        val tickets = read(session)
        val before = known[session]
        known[session] = tickets.associate { it.key to it.changedAt }
        if (before == null) return null
        val lines = tickets
            .filter { it.key in before && before[it.key] != it.changedAt && it.changedBy != session }
            .map { TicketEvents.noteLine(it, it.changedBy?.let(chatName)) }
        return if (lines.isEmpty()) null else (listOf(TicketEvents.NOTE_HEADER) + lines).joinToString("\n")
    }

    /** Forgets [session], as when its chat closes. */
    @Synchronized
    fun forget(session: String) {
        known.remove(session)
    }
}
