package tether.tickets

import tether.cli.McpTool
import tether.cli.ToolOutput
import tether.cli.bool
import tether.cli.optionalString
import tether.cli.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * `track_ticket`: Claude adds tickets to its chat's strip and sets their Tether status. Changes only Tether's own state,
 * so it is allowed without asking. [session] is the calling chat's Claude session id; [chatName] names the open chat
 * holding a session.
 */
class TrackTicketTool(
    private val store: TicketStore,
    private val session: () -> String?,
    private val chatName: (String) -> String?,
) : McpTool {
    /** The tool's name as Claude calls it on Tether's MCP server. */
    override val name = NAME
    /** True: it changes only Tether's own ticket state, never the project or the tracker, so it runs without asking. */
    override val readOnly = true
    /** What Claude is told the tool does and when to call it. */
    override val description = """
        Shows tracker tickets (ClickUp, Linear, Jira, GitHub Issues…) in this chat's ticket strip with a status, and tells you which other chats hold them.
        Call it when you start working on a ticket, open a PR for it, stop to ask the user something about it, get blocked, or finish it.
        When asked to work through a ticket's subtickets, track all the subtickets as Queued in one call (an array) and don't track the parent.
        It never changes the tracker; update the tracker's own status with its tools as usual.
        Give a ticket's title ({"ticket": url, "title": ...}) when you read it without a tracker MCP tool, as with `gh issue view`, so its chip can show it.
        When you hand a ticket to a subagent, pass `agent` with the description you gave its Agent call, so the ticket shows who works on it.
    """.trimIndent()

    /**
     * The arguments: `ticket` (one ref or an array; each a string, or an object with `ticket` and `title`), `status`,
     * and optional `step`, `pr`, `agent` and `current`.
     */
    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("ticket") {
                put("description", "The ticket's url, or its id as the tracker shows it (CU-412, ENG-123, #88), or {\"ticket\": url or id, \"title\": its title}; or an array of them.")
                putJsonArray("anyOf") {
                    add(REF_SCHEMA)
                    add(TITLED_REF_SCHEMA)
                    add(buildJsonObject { put("type", "array"); putJsonObject("items") { putJsonArray("anyOf") { add(REF_SCHEMA); add(TITLED_REF_SCHEMA) } } })
                }
            }
            putJsonObject("status") {
                put("type", "string")
                putJsonArray("enum") { TicketStatus.entries.forEach { add(JsonPrimitive(it.label)) } }
            }
            putJsonObject("step") { put("type", "string"); put("description", "One line on what you're doing now.") }
            putJsonObject("pr") { put("type", "string"); put("description", "The pull request, as #57 or its url.") }
            putJsonObject("agent") { put("type", "string"); put("description", "The description of the Agent call you handed the ticket to, when a subagent works on it.") }
            putJsonObject("current") { put("type", "boolean"); put("description", "Make it the chat's current ticket. Defaults to true for Working; ignored for an array.") }
        }
        putJsonArray("required") { add(JsonPrimitive("ticket")); add(JsonPrimitive("status")) }
    }

    /** Tracks the tickets [args] names in the calling chat and replies with [TicketEvents.reply]; an error when it tracked none. */
    override fun call(args: JsonObject): ToolOutput {
        val session = session() ?: return ToolOutput("This chat has no session yet.", isError = true)
        val given = givenRefs(args).ifEmpty { return ToolOutput("Give ticket.", isError = true) }
        val refs = given.map { it.ref }
        val titles = given.mapNotNull { g -> g.title?.let { g.ref to it } }.toMap()
        val status = args.str("status")?.let(TicketStatus::parse)
            ?: return ToolOutput("Give status: one of ${TicketStatus.entries.joinToString { it.label }}.", isError = true)
        val out = store.track(session, refs, status, args.optionalString("step"), args.optionalString("pr"), args.bool("current"), titles, args.optionalString("agent"))
        val (parent, alsoIn) = store.read { book ->
            val parents = out.tickets.map { it.parent }.distinct()
            val parentDisplay = parents.singleOrNull()?.let { book.ticket(it)?.displayId ?: it.id }.takeIf { refs.size > 1 }
            parentDisplay to out.tickets.flatMap { t -> book.holders(t.key).filter { it != session }.map { "'${chatName(it) ?: "another chat"}', ${t.status?.label}" } }.distinct()
        }
        val text = TicketEvents.reply(out.tickets, status, parent, alsoIn, out.unknown)
        return ToolOutput(text, isError = out.tickets.isEmpty())
    }

    /** The refs in [args]' `ticket` (one or an array), each with the title given for it; blank refs are dropped. */
    private fun givenRefs(args: JsonObject): List<GivenRef> = when (val value = args["ticket"]) {
        is JsonArray -> value.mapNotNull(::givenRef)
        null -> emptyList()
        else -> listOfNotNull(givenRef(value))
    }

    /** One `ticket` entry, a string or `{"ticket", "title"}`, as its trimmed ref and title; null when it has no ref. */
    private fun givenRef(entry: JsonElement): GivenRef? {
        val obj = entry as? JsonObject
        val ref = obj?.optionalString("ticket") ?: (entry as? JsonPrimitive)?.content?.trim()?.ifEmpty { null } ?: return null
        return GivenRef(ref, obj?.optionalString("title"))
    }

    /** One ticket named in `ticket`: its [ref], and the [title] given with it. */
    private data class GivenRef(val ref: String, val title: String?)

    companion object {
        /** The tool's name on Tether's MCP server. */
        const val NAME = "track_ticket"
        /** How the tool's calls appear in the CLI stream and transcripts. */
        const val FULL_NAME = "mcp__tether__$NAME"

        private val REF_SCHEMA = buildJsonObject { put("type", "string") }
        private val TITLED_REF_SCHEMA = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("ticket") { put("type", "string") }
                putJsonObject("title") { put("type", "string") }
            }
            putJsonArray("required") { add(JsonPrimitive("ticket")) }
        }
    }
}
