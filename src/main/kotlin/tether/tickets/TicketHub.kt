package tether.tickets

import tether.settings.TetherSettings
import tether.cli.str
import tether.git.runGh
import com.intellij.openapi.application.ApplicationManager
import java.io.File
import tether.session.AgentState
import tether.session.Chat
import tether.session.ChatItem
import tether.session.ToolStatus
import java.util.concurrent.atomic.AtomicBoolean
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
    /** Fills in untitled GitHub issues through `gh`; asked after every change while tickets are on. */
    private val issueTitles = IssueTitles(
        store = store,
        dir = { File(project.basePath ?: System.getProperty("user.home")) },
        gh = ::runGh,
        run = { work -> ApplicationManager.getApplication().executeOnPooledThread(work) },
    )
    /** Whether [issueTitles] is asked after changes yet; the first [attach] starts it, for as long as the project is open. EDT. */
    private var titlesStarted = false
    /** Set while a coalesced [TicketStore.refresh] waits on the EDT, so a burst of work changes redraws once. */
    private val refreshPending = AtomicBoolean()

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
     * Starts following [chat]: its tickets and ticket-note baseline follow a change of session id, other chats'
     * changes show in its log, and while its tickets are shared with another chat or worked on by its subagents, every
     * chat's tickets are redrawn when its work changes (see [Chat.watchWork]), so cards show what it and its subagents
     * are doing. The first
     * chat attached also starts filling in untitled GitHub issues ([IssueTitles]). Returns what stops it and forgets
     * its baseline. EDT.
     */
    fun attach(chat: Chat): () -> Unit {
        if (!titlesStarted) {
            titlesStarted = true
            store.subscribe { change -> if (enabled() && change.keys.any { it.tracker == IssueTitles.GITHUB }) issueTitles.fill() }
            if (enabled()) issueTitles.fill()
        }
        chat.onSessionMoved = { from, to ->
            store.moveChat(from, to)
            notes.move(from, to)
        }
        val unsubscribe = store.subscribe { change -> showElsewhere(chat, change) }
        val unwatch = chat.watchWork { if (enabled() && involved(chat)) refreshSoon() }
        return {
            unsubscribe()
            unwatch()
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

    /** Whether a card shows what [chat] is doing: see [TicketBook.involves]. */
    private fun involved(chat: Chat): Boolean {
        val session = chat.session.sessionId ?: return false
        return store.read { it.involves(session) }
    }

    /** Redraws every chat's tickets once on the EDT, however many work changes ask for it before then. Any thread. */
    private fun refreshSoon() {
        if (!refreshPending.compareAndSet(false, true)) return
        ApplicationManager.getApplication().invokeLater {
            refreshPending.set(false)
            store.refresh()
        }
    }

    /** What [chat] is doing, for a card listing the chats holding a ticket. */
    fun activity(chat: Chat): TicketMessages.Activity = when {
        chat.waiting -> TicketMessages.Activity.NEEDS_YOU
        chat.busy -> TicketMessages.Activity.WORKING
        else -> TicketMessages.Activity.IDLE
    }

    /**
     * The subagents working on [ticket], as the chat with [self] shows them: each link's Agent call in its open chat.
     * A link whose chat is closed is left out, and so is one with no call in its chat (as after a reload, which
     * restores no tool calls) unless that chat is busy, when the call is about to start.
     */
    fun agents(ticket: Ticket, self: String): List<TicketMessages.AgentView> = ticket.agents.mapNotNull { link ->
        val chat = chatFor(link.session) ?: return@mapNotNull null
        val call = chat.agentCall(link.name)
        if (call == null && !chat.busy) return@mapNotNull null
        val info = call?.agent
        TicketMessages.AgentView(
            name = link.name,
            kind = info?.subagentType ?: call?.input?.str("subagent_type"),
            state = agentState(call),
            lastTool = info?.lastTool?.takeIf { info.state == AgentState.RUNNING },
            chat = if (link.session == self) null else chat.title,
        )
    }

    /** Where Agent [call] stands: its subagent's state once the CLI reports on it, else what its tool status says. */
    private fun agentState(call: ChatItem.ToolCall?): TicketMessages.AgentView.State = when (call?.agent?.state) {
        AgentState.RUNNING -> TicketMessages.AgentView.State.RUNNING
        AgentState.DONE -> TicketMessages.AgentView.State.DONE
        AgentState.FAILED -> TicketMessages.AgentView.State.FAILED
        null -> when (call?.status) {
            null, ToolStatus.RUNNING, ToolStatus.AWAITING_PERMISSION -> TicketMessages.AgentView.State.STARTING
            ToolStatus.DONE -> TicketMessages.AgentView.State.DONE
            ToolStatus.ERROR, ToolStatus.DENIED -> TicketMessages.AgentView.State.FAILED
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
