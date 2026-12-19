package tether.tickets

import tether.cli.McpTool
import tether.cli.ToolOutput
import tether.cli.arr
import tether.cli.optionalString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * `show_tickets`: Claude shows a list of tracker tickets as cards in its reply, each with an Add to List button. The
 * page draws the cards from the call's input; the call itself adds the tickets to the chat's All… as seen tickets.
 * Changes only Tether's own state, so it is allowed without asking. [session] gives the calling chat's Claude session id, null
 * before it has one.
 */
class ShowTicketsTool(
    private val store: TicketStore,
    private val session: () -> String?,
) : McpTool {
    /** The tool's name as Claude calls it on Tether's MCP server. */
    override val name = NAME
    /** True: it changes only Tether's own ticket state, never the project or the tracker, so it runs without asking. */
    override val readOnly = true
    /** What Claude is told the tool does and when to call it. */
    override val description = """
        Shows tracker tickets (ClickUp, Linear, Jira, GitHub Issues…) to the user as cards in this chat, each with an Add to List button.
        Use it whenever you show the user tickets: a single ticket you were asked to read, fetch or look up, search results, a backlog or a sprint.
        Use it instead of a markdown list, table or heading with the ticket's id and title, and don't repeat them in text; after the cards, give what the user asked for, such as a ticket's description, comments or a summary.
        Split them into groups with headings when the user asked for them grouped (by status, by assignee…).
        When the user presses Add to List, the ticket is tracked as Queued in this chat and you are asked to assign it to them in the tracker.
        It never changes the tracker.
    """.trimIndent()

    /** The arguments: `tracker`, and `groups` (each with an optional `heading` and its `tickets`) or a flat `tickets`. */
    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("tracker") { put("type", "string"); put("description", "The tracker the tickets are in: ClickUp, Linear, Jira, GitHub…") }
            putJsonObject("tickets") { put("type", "array"); put("items", TICKET_SCHEMA); put("description", "The tickets, when they aren't grouped.") }
            putJsonObject("groups") {
                put("type", "array")
                put("description", "The tickets in groups, each under its heading.")
                putJsonObject("items") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("heading") { put("type", "string") }
                        putJsonObject("tickets") { put("type", "array"); put("items", TICKET_SCHEMA) }
                    }
                    putJsonArray("required") { add(JsonPrimitive("tickets")) }
                }
            }
        }
        putJsonArray("required") { add(JsonPrimitive("tracker")) }
    }

    /** Adds the tickets [args] lists to the calling chat's seen tickets; an error when it lists none. */
    override fun call(args: JsonObject): ToolOutput {
        val session = session() ?: return ToolOutput("This chat has no session yet.", isError = true)
        val tracker = args.optionalString("tracker") ?: return ToolOutput("Give tracker.", isError = true)
        val shown = shownIn(args, tracker).ifEmpty { return ToolOutput("Give tickets, each with an id and a title.", isError = true) }
        store.show(session, shown)
        val count = if (shown.size == 1) "1 ticket" else "${shown.size} tickets"
        return ToolOutput("Showed the user $count as cards; don't list their ids and titles again in text, but give any details the user asked for. If the user adds one to this chat's tickets, you'll be asked to assign it to them.")
    }

    companion object {
        /** The tool's name on Tether's MCP server. */
        const val NAME = "show_tickets"
        /** How the tool's calls appear in the CLI stream and transcripts. */
        const val FULL_NAME = "mcp__tether__$NAME"

        private val TICKET_SCHEMA = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("id") { put("type", "string"); put("description", "The id as the tracker shows it: ENG-123, CU-412, #88.") }
                putJsonObject("title") { put("type", "string") }
                putJsonObject("url") { put("type", "string") }
                putJsonObject("status") { put("type", "string"); put("description", "Its status in the tracker.") }
                putJsonObject("assignee") { put("type", "string"); put("description", "Who it is assigned to, by name; leave out when no one is.") }
            }
            putJsonArray("required") { add(JsonPrimitive("id")); add(JsonPrimitive("title")) }
        }

        /** Every ticket in [args]' `groups` and `tickets`, in order, as tickets of [tracker]; entries without an id or title are skipped. */
        fun shownIn(args: JsonObject, tracker: String): List<ShownTicket> {
            val groups = args.arr("groups").orEmpty().mapNotNull { (it as? JsonObject)?.arr("tickets") }
            return (groups + listOfNotNull(args.arr("tickets"))).flatMap { list: JsonArray ->
                list.mapNotNull { (it as? JsonObject)?.let { obj -> ShownTicket.from(obj, tracker) } }
            }
        }

        /** What Claude is sent when the user adds [ticket] to the chat's tickets: a request to assign it to them in its tracker. */
        fun assignRequest(ticket: ShownTicket): String =
            "I added ${ticket.id} (${ticket.title}) to this chat's tickets. Assign it to me in ${ticket.tracker}, " +
                "and don't start on it until I ask."
    }
}

/**
 * One ticket as `show_tickets` listed it: [id] as the tracker shows it, its [title], and its [url], [trackerStatus] and
 * [assignee] when given; [tracker] is the tracker's name as Claude wrote it.
 */
data class ShownTicket(
    val tracker: String,
    val id: String,
    val title: String,
    val url: String? = null,
    val trackerStatus: String? = null,
    val assignee: String? = null,
) {
    /**
     * The ticket as a [Spotted] one: keyed by its url, as `track_ticket` keys a bare url, or else by [tracker] and [id];
     * the display id is always [id]. Null for a `#88` id without a url, which names a ticket only within its repo.
     */
    fun spotted(): Spotted? {
        val bare = url?.let(TicketUrls::bare)
        if (bare == null && id.startsWith(REPO_NUMBER_PREFIX)) return null
        val key = bare?.key ?: TicketKey(TicketSpotter.trackerKey(tracker) ?: UNKNOWN_TRACKER, id)
        return Spotted(key, title, bare?.url, id, trackerStatus, parent = null)
    }

    companion object {
        private const val REPO_NUMBER_PREFIX = "#"
        private const val UNKNOWN_TRACKER = "tracker"

        /** [obj] (one entry of `tickets`) as a ticket of [tracker]; null without an id or a title. */
        fun from(obj: JsonObject, tracker: String): ShownTicket? {
            val id = obj.optionalString("id") ?: return null
            val title = obj.optionalString("title") ?: return null
            return ShownTicket(tracker, id, title, obj.optionalString("url"), obj.optionalString("status"), obj.optionalString("assignee"))
        }
    }
}
