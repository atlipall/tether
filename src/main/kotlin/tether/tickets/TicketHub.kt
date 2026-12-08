package tether.tickets

import tether.settings.TetherSettings
import tether.session.Chat
import tether.session.ChatItem.TicketEvent
import tether.session.ChatItem.TicketEvent.Source
import tether.session.Chats
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.project.Project
import java.util.concurrent.atomic.AtomicLong

/**
 * Connects the [TicketStore] to the open chats: feeds it their tool results, puts `track_ticket`'s replies and other
 * chats' changes in their logs as rows, gives each chat's next message its [TicketNotes] note, and moves a chat's
 * tickets when its session id changes.
 */
@Service(Service.Level.PROJECT)
class TicketHub(private val project: Project) {
    /** The project's ticket store. */
    private val store get() = TicketStore.getInstance(project)
    /** Numbers the live ticket rows, so their ids never repeat. */
    private val rows = AtomicLong()
    /** Each open chat's baseline for its next ticket note. */
    private val notes = TicketNotes(
        read = { session -> store.read { it.view(session).tracked } },
        chatName = ::chatName,
        clock = { store.clock() },
    )

    /** The open chat whose Claude session is [session], or null. */
    fun chatFor(session: String): Chat? = project.serviceIfCreated<Chats>()?.all()?.firstOrNull { it.session.sessionId == session }

    /** The title of the open chat whose Claude session is [session], or null. */
    fun chatName(session: String): String? = chatFor(session)?.title

    /**
     * Starts following [chat]: its tickets and ticket-note baseline follow a change of session id, and other chats'
     * changes show in its log. Returns what stops it and forgets its baseline. EDT.
     */
    fun attach(chat: Chat): () -> Unit {
        chat.onSessionMoved = { from, to ->
            store.moveChat(from, to)
            notes.move(from, to)
        }
        val unsubscribe = store.subscribe { change -> showElsewhere(chat, change) }
        return {
            unsubscribe()
            chat.onSessionMoved = null
            chat.session.sessionId?.let(notes::forget)
        }
    }

    /**
     * A tool in [chat] finished: spot tickets in its result, or show `track_ticket`'s reply as a row. Does nothing while
     * tickets are off in the settings. Background thread.
     */
    fun toolOutput(chat: Chat, name: String, content: String) {
        if (!enabled()) return
        if (name == TrackTicketTool.FULL_NAME) {
            TicketEvents.fromReply(nextId(), content)?.let(chat::addItem)
            return
        }
        val session = chat.session.sessionId ?: return
        store.spot(session, name, content)
    }

    /** The ticket note for [chat]'s next message, or null; always null while tickets are off in the settings. */
    fun note(chat: Chat): String? = if (enabled()) chat.session.sessionId?.let(notes::note) else null

    /**
     * A status change made by another chat or the user, on a ticket [chat] tracks, as a dashed row in its log; none
     * while tickets are off in the settings.
     */
    private fun showElsewhere(chat: Chat, change: TicketStore.Change) {
        if (!enabled()) return
        val by = change.by ?: return
        val session = chat.session.sessionId ?: return
        if (by == session) return
        val tracked = store.read { book -> book.view(session).tracked.filter { it.key in change.keys } }
        for (t in tracked) {
            val source = if (by == Ticket.USER) Source.USER else Source.OTHER
            chat.addItem(TicketEvent(nextId(), listOf(t.displayId), t.status?.label ?: "No status", t.pr, null, source, if (source == Source.OTHER) chatName(by) else null))
        }
    }

    /** A fresh id for a live ticket row: `ticket-N`, which can't clash with transcript rows' ids. */
    private fun nextId() = "ticket-${rows.incrementAndGet()}"

    companion object {
        /** The project's hub. */
        fun getInstance(project: Project): TicketHub = project.service()

        /** Whether tickets are on in the settings (Track tickets in chats); see `TetherSettings.State.tickets`. */
        fun enabled(): Boolean = TetherSettings.getInstance().state.tickets
    }
}
