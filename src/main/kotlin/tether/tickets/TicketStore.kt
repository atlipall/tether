package tether.tickets

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import org.jetbrains.annotations.TestOnly
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The project's [TicketBook], shared by every chat. Changes run under one lock, in arrival order, so the latest wins.
 * Listeners hear of each change through [deliver] (on the EDT), after the lock is released; one that throws is logged
 * and doesn't stop the others. Saved in the workspace
 * file as the book's JSON; state that doesn't load starts empty, with a warning.
 */
@Service(Service.Level.PROJECT)
@State(name = "TetherTickets", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class TicketStore : PersistentStateComponent<TicketStore.State> {
    /** The stored form: the book's JSON. */
    class State : BaseState() {
        var json by string()
    }

    /** Which tickets changed, and who changed a status: a session id, [Ticket.USER], or null for any other change. */
    data class Change(val keys: Set<TicketKey>, val by: String?)

    /** Hears of each [Change]; called through [deliver]. An empty [Change.keys] means refresh everything. */
    fun interface Listener {
        /** Called once per change. */
        fun changed(change: Change)
    }

    private val lock = Any()
    private var book = TicketBook()
    private val listeners = CopyOnWriteArrayList<Listener>()

    /** Epoch millis for [Ticket.changedAt]. */
    var clock: () -> Long = System::currentTimeMillis
        @TestOnly set

    /** How listener calls are run: later on the EDT. */
    var deliver: (() -> Unit) -> Unit = { ApplicationManager.getApplication().invokeLater(it) }
        @TestOnly set

    /** Adds [listener]; returns what removes it. */
    fun subscribe(listener: Listener): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    /** Runs [block] on the book under the lock. [block] must only read and must not keep the book. */
    fun <T> read(block: (TicketBook) -> T): T = synchronized(lock) { block(book) }

    /** Reads a tool result from [session]'s chat; anything that isn't a tracker's ticket result is ignored. Any thread. */
    fun spot(session: String, toolName: String, content: String) {
        val tracker = TicketSpotter.trackerOf(toolName) ?: return
        val result = TicketSpotter.spot(tracker, content) ?: return
        changeAny { it.spotted(session, result) }
    }

    /** Adds the tickets `show_tickets` listed to [session]'s chat as seen; see [TicketBook.show]. */
    fun show(session: String, shown: List<ShownTicket>) = changeAny { it.show(session, shown.mapNotNull(ShownTicket::spotted)) }

    /**
     * The user added [shown] from a `show_tickets` card in [session]'s chat; see [TicketBook.addShown]. False, changing
     * nothing, for a ticket Tether can't store (see [ShownTicket.spotted]).
     */
    fun addShown(session: String, shown: ShownTicket): Boolean {
        val spotted = shown.spotted() ?: return false
        change(Ticket.USER) { setOf(it.addShown(session, spotted, clock()).key) }
        return true
    }

    /** Fills in an untitled record; see [TicketBook.fillIn]. */
    fun fillIn(key: TicketKey, title: String, trackerStatus: String?) = changeAny { if (it.fillIn(key, title, trackerStatus)) setOf(key) else emptySet() }

    /** See [TicketBook.track]. */
    fun track(
        session: String, refs: List<String>, status: TicketStatus, step: String?, pr: String?, current: Boolean?,
        titles: Map<String, String> = emptyMap(), agent: String? = null,
    ): TicketBook.Tracked {
        var out: TicketBook.Tracked? = null
        change(session) { b -> b.track(session, refs, status, step, pr, current, clock(), titles, agent).also { out = it }.tickets.mapTo(LinkedHashSet()) { it.key } }
        return out!!
    }

    /** Sets a ticket's status on the user's behalf; see [TicketBook.setStatus]. */
    fun setStatus(session: String, key: TicketKey, status: TicketStatus) =
        change(Ticket.USER) { if (it.setStatus(session, key, status, clock())) setOf(key) else emptySet() }

    /** Adds [key] to [session]'s list; see [TicketBook.add]. */
    fun add(session: String, key: TicketKey) = change(null) { if (it.add(session, key)) setOf(key) else emptySet() }

    /** Removes [key] from [session]'s list; see [TicketBook.remove]. */
    fun remove(session: String, key: TicketKey) = change(null) { if (it.remove(session, key)) setOf(key) else emptySet() }

    /** Tells every listener to redraw everything, for a change outside the book such as how the strip shows tickets. */
    fun refresh() = change(null) { emptySet() }

    /** Moves a chat's tickets from session [from] to [to]; see [TicketBook.moveChat]. */
    fun moveChat(from: String, to: String) = change(null) { it.moveChat(from, to); emptySet() }

    /** [change] for a [block] that reports every key it changed: tells no one when it changed none. */
    private fun changeAny(block: (TicketBook) -> Set<TicketKey>) {
        val keys = synchronized(lock) { block(book) }
        if (keys.isNotEmpty()) announce(Change(keys, null))
    }

    /** Runs [block] under the lock, then tells every listener what it changed; [by] is who changed a status. */
    private fun change(by: String?, block: (TicketBook) -> Set<TicketKey>) {
        announce(Change(synchronized(lock) { block(book) }, by))
    }

    /** Tells every listener of [change], through [deliver]. */
    private fun announce(change: Change) {
        deliver { listeners.forEach { notify(it, change) } }
    }

    /** Calls [listener] with [change]; a listener that throws is logged, so the ones after it still hear of it. */
    private fun notify(listener: Listener, change: Change) {
        runCatching { listener.changed(change) }.onFailure { LOG.warn("A ticket listener failed", it) }
    }

    override fun getState(): State = State().apply { json = synchronized(lock) { book.toJson() } }

    override fun loadState(state: State) {
        val text = state.json
        val loaded = text?.let(TicketBook::fromJson)
        if (text != null && loaded == null) LOG.warn("Couldn't read the saved tickets; starting with none.")
        synchronized(lock) { book = loaded ?: TicketBook() }
    }

    companion object {
        private val LOG = logger<TicketStore>()

        /** The store of [project]. */
        fun getInstance(project: Project): TicketStore = project.service()
    }
}
