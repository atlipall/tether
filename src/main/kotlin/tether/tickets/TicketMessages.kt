package tether.tickets

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** What the page is told about a chat's tickets, and the tab title that names the current one. */
object TicketMessages {
    /** Another chat holding a ticket: its name, its folder's name, and whether the ticket is its current one. */
    data class Other(val chat: String, val folder: String, val current: Boolean)

    /**
     * The `tickets` message: [view]'s tracked and seen tickets, each with its parent's display id, the other chats
     * holding it ([others]) and its last change, named by [lastBy] ("you" for the user, "this chat" for [self]); and
     * whether the strip shows [cards] instead of chips.
     */
    fun snapshot(
        view: TicketBook.ChatView, parentOf: (TicketKey) -> Ticket?, others: (TicketKey) -> List<Other>, lastBy: (String) -> String?, self: String,
        cards: Boolean,
    ): JsonObject = buildJsonObject {
        put("type", "tickets")
        put("cards", cards)
        view.current?.let { put("current", it.toString()) }
        putJsonArray("tracked") { view.tracked.forEach { add(entry(it, parentOf, others, lastBy, self)) } }
        putJsonArray("seen") { view.seen.forEach { add(entry(it, parentOf, others, lastBy, self)) } }
    }

    /** The `tickets` message while tickets are off in the settings: the page hides the strip and closes its popover. */
    fun off(): JsonObject = buildJsonObject {
        put("type", "tickets")
        put("enabled", false)
    }

    /** One ticket as the page shows it: see [snapshot] for what [parentOf], [others], [lastBy] and [self] supply. */
    private fun entry(t: Ticket, parentOf: (TicketKey) -> Ticket?, others: (TicketKey) -> List<Other>, lastBy: (String) -> String?, self: String) = buildJsonObject {
        put("key", t.key.toString())
        put("tracker", t.key.tracker)
        put("displayId", t.displayId)
        t.title?.let { put("title", it) }
        t.url?.let { put("url", it) }
        t.status?.let { put("status", it.id); put("statusLabel", it.label) }
        t.step?.let { put("step", it) }
        t.trackerStatus?.let { put("trackerStatus", it) }
        t.pr?.let { put("pr", it) }
        t.parent?.let { key -> put("parent", key.toString()); parentOf(key)?.let { put("parentDisplayId", it.displayId); it.title?.let { title -> put("parentTitle", title) } } }
        putJsonArray("alsoIn") {
            others(t.key).forEach { o -> add(buildJsonObject { put("chat", o.chat); put("folder", o.folder); put("current", o.current) }) }
        }
        if (t.changedAt != null && t.changedBy != null) putJsonObject("lastChange") {
            put("at", t.changedAt)
            put("by", when (t.changedBy) { Ticket.USER -> "you"; self -> "this chat"; else -> lastBy(t.changedBy) ?: "another chat" })
        }
    }

    /** [title] with the current ticket's display id after it. */
    fun tabTitle(title: String, current: Ticket?): String = current?.let { "$title · ${it.displayId}" } ?: title
}
