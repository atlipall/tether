package tether.tickets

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
    private val store get() = TicketStore.getInstance(project)
    private val rows = AtomicLong()
    private val notes = TicketNotes(
        read = { session -> store.read { it.view(session).tracked } },
        chatName = ::chatName,
    )

    /** The open chat whose Claude session is [session], or null. */
    fun chatFor(session: String): Chat? = project.serviceIfCreated<Chats>()?.all()?.firstOrNull { it.session.sessionId == session }

    /** The title of the open chat whose Claude session is [session], or null. */
    fun chatName(session: String): String? = chatFor(session)?.title

    /** Starts following [chat]; returns what stops it. EDT. */
    fun attach(chat: Chat): () -> Unit {
        chat.onSessionMoved = { from, to -> store.moveChat(from, to) }
        val unsubscribe = store.subscribe { change -> showElsewhere(chat, change) }
        return {
            unsubscribe()
            chat.onSessionMoved = null
            chat.session.sessionId?.let(notes::forget)
        }
    }

    /** A tool in [chat] finished: spot tickets in its result, or show `track_ticket`'s reply as a row. Background thread. */
    fun toolOutput(chat: Chat, name: String, content: String) {
        if (name == TrackTicketTool.FULL_NAME) {
            TicketEvents.fromReply(nextId(), content)?.let(chat::addItem)
            return
        }
        val session = chat.session.sessionId ?: return
        store.spot(session, name, content)
    }

    /** The ticket note for [chat]'s next message, or null. */
    fun note(chat: Chat): String? = chat.session.sessionId?.let(notes::note)

    /** A status change made by another chat or the user, on a ticket [chat] tracks, as a dashed row in its log. */
    private fun showElsewhere(chat: Chat, change: TicketStore.Change) {
        val by = change.by ?: return
        val session = chat.session.sessionId ?: return
        if (by == session) return
        val tracked = store.read { book -> book.view(session).tracked.filter { it.key in change.keys } }
        for (t in tracked) {
            val source = if (by == Ticket.USER) Source.USER else Source.OTHER
            chat.addItem(TicketEvent(nextId(), listOf(t.displayId), t.status?.label ?: "No status", t.pr, null, source, if (source == Source.OTHER) chatName(by) else null))
        }
    }

    private fun nextId() = "ticket-${rows.incrementAndGet()}"

    companion object {
        /** The project's hub. */
        fun getInstance(project: Project): TicketHub = project.service()
    }
}
