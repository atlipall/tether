package tether.tickets

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import com.intellij.openapi.diagnostic.logger
import java.net.URI

/**
 * Finds tickets in the results of tracker MCP tools. Works from field names any tracker uses, so it needs no setup per
 * tracker. Never throws: a result it can't read is skipped.
 */
object TicketSpotter {
    /** A plain list with more tickets than this is a search: it updates tickets Tether holds but adds no seen ones. */
    const val MAX_SEEN_FROM_LIST = 10

    private const val MCP_PREFIX = "mcp__"
    private const val TETHER_PREFIX = "mcp__tether__"
    private val ID_FIELDS = listOf("id", "key", "identifier", "number", "custom_id")
    private val DISPLAY_FIELDS = listOf("custom_id", "identifier", "key")
    private val TITLE_FIELDS = listOf("name", "title", "summary")
    private val URL_FIELDS = listOf("html_url", "url", "permalink")
    private const val REST_PATH = "/rest/"
    private val CHILD_FIELDS = listOf("subtasks", "children", "sub_issues", "subIssues")
    private val LIST_FIELDS = listOf("tasks", "issues", "items", "nodes")
    private val KNOWN_TRACKERS = listOf("clickup" to "clickup", "linear" to "linear", "jira" to "jira", "atlassian" to "jira", "github" to "github")
    private val LOG = logger<TicketSpotter>()

    /** The tickets in one result; [addsSeen] are those that may become seen tickets, the rest only update held ones. */
    data class Result(val tickets: List<Spotted>, val addsSeen: Set<TicketKey>)

    /** The tracker an MCP tool belongs to, from its server's name; null for Tether's own tools and for non-MCP tools. */
    fun trackerOf(toolName: String): String? {
        if (!toolName.startsWith(MCP_PREFIX) || toolName.startsWith(TETHER_PREFIX)) return null
        val server = toolName.removePrefix(MCP_PREFIX).substringBefore("__").lowercase()
        return trackerKey(server.removePrefix("claude_ai_"))
    }

    /**
     * How a tracker named [name] (an MCP server's name, or as Claude wrote it) is keyed: a known tracker by its own key,
     * any other by its lower-case letters and digits; null when it has none.
     */
    fun trackerKey(name: String): String? {
        val plain = name.lowercase()
        KNOWN_TRACKERS.firstOrNull { (word, _) -> word in plain }?.let { return it.second }
        return plain.filter(Char::isLetterOrDigit).ifEmpty { null }
    }

    /** The tickets [content] (a tool result's text) shows for [tracker]; null when it isn't JSON or holds none. */
    fun spot(tracker: String, content: String): Result? {
        val root = try {
            Json.parseToJsonElement(content)
        } catch (e: Exception) {
            LOG.debug("Not a JSON tool result", e)
            return null
        }
        val listed = listedObjects(root)
        val top = listed ?: listOfNotNull(root as? JsonObject)
        val pairs = top.mapNotNull { obj -> ticket(tracker, obj, parent = null, nested = false)?.let { obj to it } }
        if (pairs.isEmpty()) return null
        val tickets = pairs.map { it.second }
        val children = pairs.flatMap { (obj, t) -> children(tracker, obj, t.key) }
        val sameParent = tickets.mapTo(HashSet()) { it.parent }.singleOrNull() != null
        val searched = listed != null && tickets.size > MAX_SEEN_FROM_LIST && !sameParent
        val addsSeen = (if (searched) emptyList() else tickets) + children
        return Result(tickets + children, addsSeen.mapTo(LinkedHashSet()) { it.key })
    }

    /** The objects of a list result (an array, or an object wrapping one); null for a single object. */
    private fun listedObjects(root: JsonElement): List<JsonObject>? = when (root) {
        is JsonArray -> root.filterIsInstance<JsonObject>()
        is JsonObject -> LIST_FIELDS.firstNotNullOfOrNull { root[it] as? JsonArray }?.filterIsInstance<JsonObject>()
        else -> null
    }

    private fun children(tracker: String, obj: JsonObject, parent: TicketKey): List<Spotted> =
        CHILD_FIELDS.firstNotNullOfOrNull { childList(field(obj, it)) }.orEmpty()
            .mapNotNull { ticket(tracker, it, parent, nested = true) }

    private fun childList(value: JsonElement?): List<JsonObject>? = when (value) {
        is JsonArray -> value.filterIsInstance<JsonObject>()
        is JsonObject -> listedObjects(value)
        else -> null
    }

    /** [obj] as a ticket; a [nested] one (a subticket inside its parent) needs no url. */
    private fun ticket(tracker: String, obj: JsonObject, parent: TicketKey?, nested: Boolean): Spotted? {
        val id = ID_FIELDS.firstNotNullOfOrNull { text(obj[it]) } ?: return null
        val title = TITLE_FIELDS.firstNotNullOfOrNull { text(field(obj, it)) } ?: return null
        val url = URL_FIELDS.firstNotNullOfOrNull { text(obj[it]) }?.takeIf { it.startsWith("http") } ?: browseUrl(obj)
        if (url == null && !nested) return null
        val display = DISPLAY_FIELDS.firstNotNullOfOrNull { text(obj[it]) } ?: text(obj["number"])?.let { "#$it" } ?: id
        val ownParent = parentId(obj)?.let { TicketKey(tracker, it) }
        return Spotted(TicketKey(tracker, id), title, url, display, trackerStatus(obj), parent ?: ownParent)
    }

    /**
     * The page a Jira issue opens at, `https://<host>/browse/<key>`, built from its `self` REST url's host and its key;
     * null when [obj] has no REST `self` url or no key. `self` itself returns JSON, so it is never the ticket's url.
     */
    private fun browseUrl(obj: JsonObject): String? {
        val self = text(obj["self"])?.let { runCatching { URI(it) }.getOrNull() } ?: return null
        val key = text(obj["key"]) ?: return null
        if (self.scheme !in setOf("http", "https") || self.rawAuthority == null || REST_PATH !in self.path.orEmpty()) return null
        return "${self.scheme}://${self.rawAuthority}/browse/$key"
    }

    private fun parentId(obj: JsonObject): String? =
        text(field(obj, "parent")) ?: text(obj["parent_id"]) ?: (field(obj, "parent") as? JsonObject)?.let { p -> ID_FIELDS.firstNotNullOfOrNull { text(p[it]) } }

    private fun trackerStatus(obj: JsonObject): String? {
        for (name in listOf("status", "state")) {
            when (val value = field(obj, name)) {
                is JsonPrimitive -> text(value)?.let { return it }
                is JsonObject -> (text(value["status"]) ?: text(value["name"]))?.let { return it }
                else -> {}
            }
        }
        return null
    }

    /** [name] in [obj], or in its Jira-style `fields` object. */
    private fun field(obj: JsonObject, name: String): JsonElement? = obj[name] ?: (obj["fields"] as? JsonObject)?.get(name)

    /** A string or number as trimmed text; null for anything else or blank. */
    private fun text(value: JsonElement?): String? =
        (value as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
}
