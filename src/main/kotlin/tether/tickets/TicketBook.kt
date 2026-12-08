package tether.tickets

import tether.cli.str
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Every ticket Tether knows in a project and which chat (by Claude session id) holds which. Holds the rules; not
 * thread-safe, see [TicketStore]. A ticket is held by a chat as tracked (it has a chip) or seen (it waits in All…);
 * a record no chat holds is dropped, unless it is the parent of one that is held.
 */
class TicketBook {
    /** One chat's tickets: [tracked] in the order they were tracked, [seen] oldest first. */
    private class Holding(
        val tracked: MutableList<TicketKey> = mutableListOf(),
        val seen: MutableList<TicketKey> = mutableListOf(),
        var current: TicketKey? = null,
    )

    /** One chat's tickets as the page shows them: tracked with Done last, then seen. */
    data class ChatView(val tracked: List<Ticket>, val seen: List<Ticket>, val current: TicketKey?)

    /** What [track] did: the tickets it changed, and the refs it couldn't find. */
    data class Tracked(val tickets: List<Ticket>, val unknown: List<String>)

    private val tickets = LinkedHashMap<TicketKey, Ticket>()
    private val chats = LinkedHashMap<String, Holding>()

    /** The record for [key], whichever chat holds it; null when none does. */
    fun ticket(key: TicketKey): Ticket? = tickets[key]

    /** [session]'s tickets as the page shows them; empty for a chat that holds none. */
    fun view(session: String): ChatView {
        val holding = chats[session] ?: return ChatView(emptyList(), emptyList(), null)
        val tracked = holding.tracked.mapNotNull(tickets::get).sortedBy { it.status == TicketStatus.DONE }
        return ChatView(tracked, holding.seen.mapNotNull(tickets::get), holding.current)
    }

    /**
     * Whether a card shows what [session]'s chat is doing: it tracks a ticket another chat also holds, or its
     * subagents work on one.
     */
    fun involves(session: String): Boolean =
        chats[session]?.tracked.orEmpty().any { holders(it).size > 1 } || tickets.values.any { t -> t.agents.any { it.session == session } }

    /** The records of [tracker] that have a url but no title yet. */
    fun untitled(tracker: String): List<Ticket> = tickets.values.filter { it.key.tracker == tracker && it.title == null && it.url != null }

    /**
     * Gives [key]'s record the [title] it lacks, and [trackerStatus] when given; a record that has a title keeps it.
     * Returns whether the record changed.
     */
    fun fillIn(key: TicketKey, title: String, trackerStatus: String?): Boolean {
        val t = tickets[key]?.takeIf { it.title == null } ?: return false
        tickets[key] = t.copy(title = title, trackerStatus = trackerStatus ?: t.trackerStatus)
        return true
    }

    /** The sessions holding [key], tracked or seen, in the order they first held anything. */
    fun holders(key: TicketKey): List<String> = chats.filterValues { key in it.tracked || key in it.seen }.keys.toList()

    /** The ticket [session]'s chat is working on, if it has one. */
    fun current(session: String): Ticket? = chats[session]?.current?.let(tickets::get)

    /** Applies one tool result seen in [session]'s chat. Returns the keys whose record or holding changed. */
    fun spotted(session: String, result: TicketSpotter.Result): Set<TicketKey> {
        val changed = LinkedHashSet<TicketKey>()
        val holding = chats.getOrPut(session, ::Holding)
        val kept = HashSet<TicketKey>()
        for (s in result.tickets) {
            val mayAdd = s.key in result.addsSeen
            val existing = existingFor(s)
            if (existing == null && !mayAdd) continue
            val merged = merge(existing, s)
            if (merged != existing) changed += s.key
            if (mayAdd) kept += s.key
            if (mayAdd && s.key !in holding.tracked && s.key !in holding.seen) {
                holding.seen += s.key
                changed += s.key
            }
        }
        trimSeen(holding, kept)
        dropUnheld()
        return changed
    }

    /**
     * `show_tickets` listed [shown] in [session]'s chat: each becomes a seen ticket there unless the chat already holds
     * it, and a record Tether already has (by url, or by tracker and display id) takes the title and tracker status
     * given. Returns the keys whose record or holding changed.
     */
    fun show(session: String, shown: List<Spotted>): Set<TicketKey> = showResolved(session, shown.map(::resolve))

    /**
     * The user pressed Add to List on [shown] in [session]'s chat: it is shown as by [show], then tracked there, Queued
     * unless it already has a status. Returns the added ticket.
     */
    fun addShown(session: String, shown: Spotted, now: Long): Ticket {
        val spotted = resolve(shown)
        showResolved(session, listOf(spotted))
        hold(chats.getOrPut(session, ::Holding), spotted.key)
        val ticket = tickets.getValue(spotted.key)
        if (ticket.status != null) return ticket
        return ticket.copy(status = TicketStatus.QUEUED, changedAt = now, changedBy = Ticket.USER).also { tickets[it.key] = it }
    }

    /** [show] for tickets already under the key of the record Tether has for them. */
    private fun showResolved(session: String, shown: List<Spotted>): Set<TicketKey> =
        spotted(session, TicketSpotter.Result(shown, shown.mapTo(LinkedHashSet()) { it.key }))

    /** [s] under the key of the record Tether already has for it ([existingFor], any record), if there is one. */
    private fun resolve(s: Spotted): Spotted {
        val known = existingFor(s, bareOnly = false) ?: return s
        return s.copy(key = known.key, url = s.url ?: known.url)
    }

    /** Makes [key] one of [holding]'s tracked tickets, moving it out of its seen ones. */
    private fun hold(holding: Holding, key: TicketKey) {
        holding.seen.remove(key)
        if (key !in holding.tracked) holding.tracked += key
    }

    /** The ticket [ref] names (a key, url, display id or raw id), first among [session]'s, then anywhere. */
    fun find(session: String, ref: String): Ticket? {
        val wanted = ref.trim()
        val mine = chats[session]?.let { it.tracked + it.seen }.orEmpty().mapNotNull(tickets::get)
        return match(mine, wanted) ?: match(tickets.values, wanted)
    }

    /**
     * Sets [status] (and [step], [pr]) on each ticket [refs] names, tracking it in [session]'s chat. An unknown url
     * becomes a bare record; an unknown ref without one is listed in [Tracked.unknown]. A single ticket becomes the
     * chat's current one when [current] is true, or is null and the status is Working; `current = false` clears it.
     * [current] is ignored for several tickets. Setting Done on the chat's current ticket clears current. [titles] gives
     * a ticket's title by its ref, for one no tool result has titled (a GitHub issue read with `gh`); a tracker's own
     * title is kept. [agent] names the subagent (its Agent call's description) [session]'s Claude handed the tickets to;
     * each ticket keeps the last [MAX_AGENTS] it was given.
     */
    fun track(
        session: String, refs: List<String>, status: TicketStatus, step: String?, pr: String?, current: Boolean?, now: Long,
        titles: Map<String, String> = emptyMap(), agent: String? = null,
    ): Tracked {
        val holding = chats.getOrPut(session, ::Holding)
        val done = mutableListOf<Ticket>()
        val unknown = mutableListOf<String>()
        for (ref in refs) {
            val found = find(session, ref) ?: TicketUrls.bare(ref)?.let { bare -> recordFor(session, bare) }
            if (found == null) {
                unknown += ref
                continue
            }
            val title = found.title ?: titles[ref]
            val agents = agent?.let { withAgent(found.agents, AgentLink(session, it)) } ?: found.agents
            val updated = found.copy(title = title, status = status, step = step, pr = pr ?: found.pr, changedAt = now, changedBy = session, agents = agents)
            tickets[found.key] = updated
            hold(holding, found.key)
            done += updated
        }
        if (refs.size == 1 && done.size == 1) {
            val key = done.single().key
            when (current ?: (status == TicketStatus.WORKING)) {
                true -> holding.current = key
                false -> if (current == false && holding.current == key) holding.current = null
            }
        }
        if (status == TicketStatus.DONE) finish(holding, done.map { it.key })
        return Tracked(done, unknown)
    }

    /** [agents] with [link] last, once, keeping the last [MAX_AGENTS]. */
    private fun withAgent(agents: List<AgentLink>, link: AgentLink): List<AgentLink> = (agents - link + link).takeLast(MAX_AGENTS)

    /** A finished ticket is no longer [holding]'s current one: clears it when it is among [keys]. */
    private fun finish(holding: Holding, keys: Collection<TicketKey>) {
        if (holding.current in keys) holding.current = null
    }

    /**
     * The user set [key]'s status from the popover in [session]'s chat; a seen ticket becomes tracked, and Done on the
     * chat's current ticket clears current.
     */
    fun setStatus(session: String, key: TicketKey, status: TicketStatus, now: Long): Boolean {
        val ticket = tickets[key] ?: return false
        val holding = chats[session] ?: return false
        if (key !in holding.tracked && key !in holding.seen) return false
        tickets[key] = ticket.copy(status = status, changedAt = now, changedBy = Ticket.USER)
        hold(holding, key)
        if (status == TicketStatus.DONE) finish(holding, listOf(key))
        return true
    }

    /** The user added seen ticket [key] to [session]'s chat; it is Queued unless it already has a status. */
    fun add(session: String, key: TicketKey): Boolean {
        val holding = chats[session] ?: return false
        if (!holding.seen.remove(key)) return false
        holding.tracked += key
        tickets[key]?.let { if (it.status == null) tickets[key] = it.copy(status = TicketStatus.QUEUED) }
        return true
    }

    /**
     * Takes [key] out of [session]'s chat one step: a tracked ticket goes back to seen, so All… can add it again; a
     * seen one is dropped, and its record goes once nothing holds it.
     */
    fun remove(session: String, key: TicketKey): Boolean {
        val holding = chats[session] ?: return false
        if (holding.current == key) holding.current = null
        val removed = if (holding.tracked.remove(key)) {
            holding.seen += key
            true
        } else {
            holding.seen.remove(key)
        }
        dropUnheld()
        return removed
    }

    /** A chat's session id changed (a forked resume): its tickets follow it. */
    fun moveChat(from: String, to: String) {
        val holding = chats.remove(from) ?: return
        chats[to] = holding
        tickets.replaceAll { _, t ->
            t.copy(changedBy = if (t.changedBy == from) to else t.changedBy, agents = t.agents.map { if (it.session == from) it.copy(session = to) else it })
        }
    }

    /**
     * The record a [bare] ticket made from a url stands for: the one under its own key, else the same ticket by
     * [sameDisplayId] (this chat's first, then any), else [bare] itself. Lets a url with another slug reach a ticket a
     * tool result already filled in, instead of making a second record.
     */
    private fun recordFor(session: String, bare: Ticket): Ticket {
        tickets[bare.key]?.let { return it }
        fun same(t: Ticket) = sameDisplayId(t, bare.key.tracker, bare.displayId, bare.url)
        val mine = chats[session]?.let { it.tracked + it.seen }.orEmpty().mapNotNull(tickets::get)
        return mine.firstOrNull(::same) ?: tickets.values.firstOrNull(::same) ?: bare
    }

    /**
     * The held record a spotted ticket updates: by key, then url, then one that is the same by [sameDisplayId]. A tool
     * result's ticket ([bareOnly]) may only fill in a bare record that way, since its own key is the tracker's.
     */
    private fun existingFor(s: Spotted, bareOnly: Boolean = true): Ticket? =
        tickets[s.key]
            ?: s.url?.let { url -> tickets.values.firstOrNull { it.url == url } }
            ?: tickets.values.firstOrNull { sameDisplayId(it, s.key.tracker, s.displayId, s.url) && (!bareOnly || isBare(it)) }

    /**
     * Whether [t] may be a bare record `track_ticket` made from its url: its key is the one its url gives. A tool
     * result's record keyed the same way also passes, which is harmless: a ticket with the same tracker and display id.
     */
    private fun isBare(t: Ticket): Boolean = t.url?.let(TicketUrls::bare)?.key == t.key

    /**
     * Whether [t] is the ticket of [tracker] shown as [displayId] at [url]. A display id like `#88` (a GitHub issue
     * number) only names a ticket within its repo, so it matches only when both urls name the same issue.
     */
    private fun sameDisplayId(t: Ticket, tracker: String, displayId: String, url: String?): Boolean {
        if (t.key.tracker != tracker || !t.displayId.equals(displayId, ignoreCase = true)) return false
        if (!displayId.startsWith(REPO_NUMBER_PREFIX)) return true
        val issue = url?.let(TicketUrls::bare)?.key ?: return false
        return t.url?.let(TicketUrls::bare)?.key == issue
    }

    /** Writes [s] over [existing] (re-keying a bare record to the tracker's id) and returns the result. */
    private fun merge(existing: Ticket?, s: Spotted): Ticket {
        val base = existing ?: Ticket(s.key, null, null, s.displayId)
        val merged = base.copy(
            key = s.key, title = s.title, url = s.url ?: base.url, displayId = s.displayId,
            trackerStatus = s.trackerStatus ?: base.trackerStatus, parent = s.parent ?: base.parent,
        )
        if (existing != null && existing.key != s.key) rekey(existing.key, s.key)
        tickets[s.key] = merged
        return merged
    }

    /** Moves every holding of [from] to [to], for a bare record that a tool result gave the tracker's own id. */
    private fun rekey(from: TicketKey, to: TicketKey) {
        tickets.remove(from)
        for (holding in chats.values) {
            holding.tracked.replaceAll { if (it == from) to else it }
            holding.seen.replaceAll { if (it == from) to else it }
            if (holding.current == from) holding.current = to
        }
    }

    /** Drops [holding]'s oldest seen tickets beyond [MAX_SEEN], never those in [keep] (the current result's). */
    private fun trimSeen(holding: Holding, keep: Set<TicketKey>) {
        while (holding.seen.size > MAX_SEEN) {
            val oldest = holding.seen.firstOrNull { it !in keep } ?: return
            holding.seen.remove(oldest)
        }
    }

    /** Forgets records no chat holds (a parent of a held one stays) and chats that hold nothing. */
    private fun dropUnheld() {
        val held = chats.values.flatMapTo(HashSet()) { it.tracked + it.seen }
        val parents = held.mapNotNullTo(HashSet()) { tickets[it]?.parent }
        tickets.keys.retainAll(held + parents)
        chats.values.removeAll { it.tracked.isEmpty() && it.seen.isEmpty() }
    }

    /** The ticket in [list] that [ref] names, trying key, url, display id then raw id in that order. */
    private fun match(list: Collection<Ticket>, ref: String): Ticket? =
        list.firstOrNull { it.key.toString() == ref }
            ?: list.firstOrNull { it.url == ref }
            ?: list.firstOrNull { it.displayId.equals(ref, ignoreCase = true) }
            ?: list.firstOrNull { it.key.id == ref }

    /** The whole book as the JSON [fromJson] reads. */
    fun toJson(): String = buildJsonObject {
        put("version", VERSION)
        putJsonArray("tickets") { tickets.values.forEach { add(ticketJson(it)) } }
        putJsonObject("chats") {
            for ((session, h) in chats) putJsonObject(session) {
                putJsonArray("tracked") { h.tracked.forEach { add(JsonPrimitive(it.toString())) } }
                putJsonArray("seen") { h.seen.forEach { add(JsonPrimitive(it.toString())) } }
                h.current?.let { put("current", it.toString()) }
            }
        }
    }.toString()

    /** One ticket as the JSON object [read] takes back; unset fields are left out. */
    private fun ticketJson(t: Ticket) = buildJsonObject {
        put("key", t.key.toString())
        t.title?.let { put("title", it) }
        t.url?.let { put("url", it) }
        put("displayId", t.displayId)
        t.status?.let { put("status", it.id) }
        t.step?.let { put("step", it) }
        t.trackerStatus?.let { put("trackerStatus", it) }
        t.pr?.let { put("pr", it) }
        t.parent?.let { put("parent", it.toString()) }
        t.changedAt?.let { put("changedAt", it) }
        t.changedBy?.let { put("changedBy", it) }
        if (t.agents.isNotEmpty()) putJsonArray("agents") { t.agents.forEach { a -> add(buildJsonObject { put("session", a.session); put("name", a.name) }) } }
    }

    companion object {
        /** Seen tickets kept per chat. */
        const val MAX_SEEN = 30
        /** Subagents kept per ticket. */
        const val MAX_AGENTS = 8
        /** How a display id that is unique only within a repo starts, as GitHub's `#88`. */
        private const val REPO_NUMBER_PREFIX = "#"
        /** The stored format's version; [fromJson] reads only this one. */
        const val VERSION = 1

        /** The book [text] holds; null when it doesn't parse or has another version. */
        fun fromJson(text: String): TicketBook? = try {
            val root = Json.parseToJsonElement(text).jsonObject
            if (root["version"]?.jsonPrimitive?.longOrNull != VERSION.toLong()) null else read(root)
        } catch (e: Exception) {
            null
        }

        /** The agent links a stored ticket's `agents` array holds; entries without a session or name are skipped. */
        private fun agents(value: JsonElement?): List<AgentLink> = (value as? JsonArray).orEmpty().mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            AgentLink(o.str("session") ?: return@mapNotNull null, o.str("name") ?: return@mapNotNull null)
        }

        /** The book [root] describes; throws on a malformed one, which [fromJson] turns into null. */
        private fun read(root: JsonObject): TicketBook {
            val book = TicketBook()
            for (element in root["tickets"]!!.jsonArray) {
                val o = element.jsonObject
                fun s(name: String) = (o[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val key = TicketKey.parse(s("key")!!)!!
                book.tickets[key] = Ticket(
                    key, s("title"), s("url"), s("displayId")!!, s("status")?.let(TicketStatus::parse), s("step"),
                    s("trackerStatus"), s("pr"), s("parent")?.let(TicketKey::parse), (o["changedAt"] as? JsonPrimitive)?.longOrNull, s("changedBy"),
                    agents(o["agents"]),
                )
            }
            for ((session, element) in root["chats"]!!.jsonObject) {
                val o = element.jsonObject
                fun keys(name: String) = (o[name] as? JsonArray).orEmpty().mapNotNull { TicketKey.parse(it.jsonPrimitive.content) }.filter(book.tickets::containsKey)
                book.chats[session] = Holding(keys("tracked").toMutableList(), keys("seen").toMutableList(), (o["current"] as? JsonPrimitive)?.content?.let(TicketKey::parse))
            }
            return book
        }
    }
}
