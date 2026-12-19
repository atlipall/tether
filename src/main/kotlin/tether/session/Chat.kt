package tether.session

import tether.cli.CliConnection
import tether.cli.ContextUsage
import tether.cli.ModelChoice
import tether.cli.PermissionMode
import tether.cli.SessionLaunch
import tether.cli.SlashCommand
import tether.cli.SlashCommands
import tether.context.AttachedFiles
import tether.context.ContextNotes
import tether.context.EditorContext
import tether.git.PullRequest
import tether.power.AwakeNeed
import tether.git.PullRequestLookup
import tether.git.WorkingTrees
import tether.messaging.ChatMessages
import tether.messaging.ChatRef
import tether.git.currentBranch
import tether.image.Attachment
import tether.image.FileAttachment
import tether.image.ImageAttachment
import tether.image.ImageFiles
import tether.image.PendingAttachments
import tether.cli.str
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

/** Receives one chat's updates. Methods may be called from any thread. */
interface SessionView {
    fun reset(items: List<ChatItem>)
    fun item(item: ChatItem)
    fun state(state: SessionState, mode: String?)

    /** The modes the agent offers; empty hides the selector. */
    fun modes(modes: List<Choice>) {}

    /**
     * The agents the chat offers and the selected one; [locked] once it has started. [canMessage] is false when the
     * selected agent can be messaged by other chats but cannot message them.
     */
    fun agent(agents: List<Agent>, selected: Agent, locked: Boolean, canMessage: Boolean = true) {}
    fun insert(text: String)

    /** What the IDE window shows for this chat (`IDE: <checkout>`); empty hides it. */
    fun checkout(text: String) {}

    /** The bar saying the checkout is on another branch than the chat's; null hides it. */
    fun branchBar(bar: BranchBar?) {}

    /** The branch the chat's checkout is on now; null (detached, no repository) hides it. */
    fun branch(name: String?) {}

    /** The GitHub pull request for the chat's branch; null hides the button that opens it. */
    fun pullRequest(pr: PullRequest?) {}

    /** What Claude is doing now (changes only); null when no turn is running. */
    fun activity(activity: Activity?) {}

    /** How full the context window is (the latest report). */
    fun context(usage: ContextUsage) {}

    /** The model and effort in use and the choices (the latest report). */
    fun model(choice: ModelChoice) {}

    /** A predicted next prompt for the empty message box, valid until the next state other than IDLE. */
    fun suggestion(text: String) {}

    /** The slash commands to offer while typing `/` at the start of the message box. */
    fun commands(commands: List<SlashCommand>) {}

    /** The messages waiting for the running turn to end, oldest first; empty hides them. */
    fun queue(messages: List<QueuedMessage>) {}

    /** The background processes running now, oldest first; empty shows none. */
    fun processes(processes: List<BackgroundProcess>) {}

    /** Remote Control's state; never told for an agent without it, which shows no control for it. */
    fun remoteControl(state: RemoteControl) {}

    /** The messages held for the user to send or discard, oldest first; empty hides them. */
    fun held(messages: List<HeldMessage>) {}

    /** Whether the chat offers Pause ([pausable]) and whether it is [paused] now, waiting for Resume or a message. */
    fun pause(pausable: Boolean, paused: Boolean) {}
}

/** A message this chat sent another that [ChatMessages.MAX_HOPS] held for the user to send or discard. */
data class HeldMessage(val id: String, val to: ChatRef, val text: String)

/** What "Revert to Before This Message" takes back to before a message, as the user chose it. */
enum class RevertChoice(val label: String, val files: Boolean, val conversation: Boolean) {
    FILES_AND_CONVERSATION("Files and Conversation", true, true),
    FILES("Files Only", true, false),
    CONVERSATION("Conversation Only", false, true),
}

/** Marks the files' state before each message of a chat, and reverts to such a mark. */
interface Checkpoints {
    /**
     * Marks the files before [item] goes out, when their folder can be reverted. [settled]: the chat was idle for at
     * least [SETTLE_MS] before it, so the IDE's file watcher has reported every write of the previous turn. Pooled
     * thread, outside every lock.
     */
    fun mark(chat: Chat, item: ChatItem.UserText, settled: Boolean)

    /**
     * Asks what to revert to before [item] ([conversation]: whether the conversation can be), and reverts the files
     * if that is chosen. Null when nothing more is to happen (cancelled, refused, or the file revert failed). EDT.
     */
    fun revert(chat: Chat, item: ChatItem.UserText, conversation: Boolean): RevertChoice?

    /** The conversation was taken back to before [item] after [revert] chose it; [filesReverted]: the files were too. EDT. */
    fun conversationRewound(chat: Chat, item: ChatItem.UserText, filesReverted: Boolean)

    companion object {
        /** How long a chat must have been idle for its previous turn's writes to have reached the IDE's file watcher. */
        const val SETTLE_MS = 1000L
    }
}

/** Tells a chat what happened in git that it did not do itself. */
interface GitNotes {
    /**
     * Calls [done] on the EDT, at once or later, exactly once, with the note for [chat]'s next message (what changed in
     * git since its last turn ended) or null. EDT.
     */
    fun note(chat: Chat, done: (String?) -> Unit)

    /** [chat]'s turn ended: what git looks like now is what it knows. On the CLI reader thread with the session lock held: must be quick. */
    fun turnEnded(chat: Chat)
}

/**
 * One chat tab's model: its own [AgentSession] and agent process, the items shown so far, and the page showing them.
 * A new chat is a draft until [start]: its agent can change, and no process runs.
 */
class Chat(
    val id: Int,
    private val spec: ChatSpec,
    history: List<ChatItem>,
    /** The uuid of the resumed transcript's newest assistant message; null for a new chat. */
    private val resumeAnchor: String? = null,
    private val connector: (SessionLaunch) -> CliConnection,
    private val editNote: (Chat) -> String?,
    /**
     * Where the user is looking, as this chat names the file; null for none (or when the setting is off). EDT, cheap:
     * it must not search for symbols.
     */
    private val editorContext: (Chat) -> EditorContext? = { null },
    /**
     * The same with the symbol, which may need a background lookup: calls `done` on the EDT, at once or later, exactly
     * once. Null means [editorContext] is already complete.
     */
    private val resolveContext: ((Chat, (EditorContext?) -> Unit) -> Unit)? = null,
    /**
     * Notes on what happened in git since the last turn; null for none. A message that goes out while a turn runs gets
     * none: Claude's own git commands in that turn would be reported back to it as someone else's. The turn's end
     * (going idle, or dying, after one ran) is reported instead.
     */
    private val gitNotes: GitNotes? = null,
    private val log: (String) -> Unit = {},
    /** When the session began (epoch millis): now for a new chat, the transcript's start for a resumed one. */
    val startedAt: Long? = null,
    /** Tools and edit checks the IDE lends this chat's Claude; null for none. */
    private val ide: IdeHost? = null,
    /** Runs IDE work off the CLI reader thread and outside the session lock. */
    private val background: (Runnable) -> Unit = { it.run() },
    /** Marks the files' state as each message goes out, so they can be reverted to it; null for none. */
    private val checkpoints: Checkpoints? = null,
    /** The agents the draft can run, Claude first. */
    val agents: List<Agent> = listOf(Agent.CLAUDE),
    agent: Agent = agents.first(),
    /** Makes an ACP agent's session from its command line. */
    private val acpSession: (List<String>, ChatListener) -> AgentSession = { _, _ -> error("No ACP agent is configured.") },
    /** Called on the EDT when the user selects an agent for the draft. */
    private val onAgentSelected: (Agent) -> Unit = {},
    /** The commands each agent last reported in any chat, offered by a chat whose own process hasn't reported yet. */
    private val commandCatalog: CommandCatalog = CommandCatalog(),
    /** The model and effort Claude runs by default, shown by a Claude draft before its process starts and reports. */
    private val modelCatalog: ModelCatalog = ModelCatalog(),
    /** The name shown until the user gives one (`main`, `main 2`, a worktree name); follows later moves, see [followCheckout]. */
    defaultName: String = spec.label,
    /** Stores a name the user gave in the session's transcript (blank: none), marked archived or not. Called off the EDT. */
    private val saveTitle: ((cwd: String, sessionId: String, title: String, archived: Boolean) -> Unit)? = null,
    /** The default name for a chat whose checkout is now called the given name, numbered past the other chats' names. */
    private val numberedName: (String) -> String = { it },
    /** What to call a chat working in a folder ([ChatNames.checkoutName]): a worktree's name, else its branch; null keeps the name. */
    private val checkoutName: (String) -> String? = { null },
    /** The pull request for a folder and branch, looked up through [background] (blocks); null looks none up. */
    private val findPullRequest: ((dir: String, branch: String) -> PullRequestLookup)? = null,
    /**
     * Runs the task once, after the given number of milliseconds, on any thread: how a pull request lookup GitHub did
     * not answer is tried again. Null never tries again.
     */
    private val retryLater: ((delayMillis: Long, task: Runnable) -> Unit)? = null,
    /** Called with [awakeNeed] whenever it may have changed, on the CLI reader thread or the EDT; never once disposed. */
    private val onAwakeNeedChanged: (AwakeNeed) -> Unit = {},
    /** Called through [background] with each finished tool's name and whole result text. */
    private val toolOutput: (Chat, String, String) -> Unit = { _, _, _ -> },
) {
    val label: String = spec.label

    /** This chat as other chats name it: `c<id>` and its current [title]. */
    val ref: ChatRef get() = ChatRef("c$id", title)

    /**
     * How many chat-to-chat hops led to the running (or last) turn: those of the message that started it, 0 for one the
     * user typed. A message this turn sends another chat goes out with one more.
     */
    @Volatile var turnHops: Int = 0
        private set

    private val heldLock = Any()
    private var heldSeq = 0
    /** Held messages, oldest first; guarded by [heldLock]. */
    private var heldMessages: List<HeldMessage> = emptyList()

    /** The messages held for the user (see [hold]), oldest first. */
    val held: List<HeldMessage> get() = synchronized(heldLock) { heldMessages }

    /** The commit HEAD was at when this chat started, recorded off the EDT shortly after; null until then or unknown. */
    @Volatile var startCommit: String? = null

    private val lock = Any()
    private val items = LinkedHashMap<String, ChatItem>()

    /** The items shown so far, oldest first. Any thread. */
    fun items(): List<ChatItem> = synchronized(lock) { items.values.toList() }

    /** The id of the latest Agent call with each description, so [agentCall] needn't scan [items]. Guarded by [lock]. */
    private val agentCallIds = HashMap<String, String>()

    init {
        history.forEach(::keep)
    }

    /** Puts [item] in [items] (and an Agent call in [agentCallIds]) under [lock]; returns the item it replaced. */
    private fun keep(item: ChatItem): ChatItem? = synchronized(lock) {
        if (item is ChatItem.ToolCall && item.name in AGENT_TOOLS) item.input.str("description")?.let { agentCallIds[it] = item.id }
        items.put(item.id, item)
    }
    @Volatile private var view: SessionView? = null

    /**
     * Told when this chat's work changes: it turns busy or idle, starts waiting for the user, or a subagent changes
     * state or the tool it is using.
     */
    private val workWatchers = CopyOnWriteArrayList<() -> Unit>()

    /** Adds [watcher] to those told when this chat's work changes (see [workWatchers]); returns what removes it. Any thread calls it. */
    fun watchWork(watcher: () -> Unit): () -> Unit {
        workWatchers += watcher
        return { workWatchers -= watcher }
    }

    /** Tells every [workWatchers] watcher; one that throws is logged, so the ones after it still hear. */
    private fun workChanged() = workWatchers.forEach { watcher -> runCatching(watcher).onFailure { logger<Chat>().warn("A work watcher failed", it) } }

    /** The latest Agent call in this chat whose description is [description]; null when there is none. */
    fun agentCall(description: String): ChatItem.ToolCall? = synchronized(lock) {
        agentCallIds[description]?.let { items[it] as? ChatItem.ToolCall }
    }

    /** Called when the session's id changes from one to another, as after a forked resume. */
    @Volatile var onSessionMoved: ((from: String, to: String) -> Unit)? = null
    /** The session id last reported, so a change to another one can be passed to [onSessionMoved]. */
    @Volatile private var knownSessionId: String? = null

    /** Shows [item] in the log and keeps it for a page reload. Any thread. */
    fun addItem(item: ChatItem) {
        keep(item)
        view?.item(item)
    }
    private var pendingInsert: String? = null

    /** The name the user gave this chat (or its resumed session); null for the default name. */
    @Volatile var customTitle: String? = ChatNames.clean(spec.title)
        private set
    /** True while [customTitle] waits to be saved, as when it changed before the session had an id. */
    private val titleUnsaved = AtomicBoolean(false)
    /** Held only by the background writes, so they write in order and never block the CLI reader thread. */
    private val titleWriteLock = Any()
    @Volatile private var archived = false

    /**
     * Called when [title] changes: on the EDT when the user renames the chat, and with the session lock held, on
     * whichever thread reported the session's state, when it follows the checkout ([followCheckout]).
     */
    @Volatile var onTitleChanged: (() -> Unit)? = null

    /** Called on the CLI reader thread, with the session lock held, when [cwd] changes (system/init reported another folder). */
    @Volatile var onCwdChanged: (() -> Unit)? = null
    @Volatile private var knownCwd: String? = null

    /** The header text the page shows (see [SessionView.checkout]). */
    @Volatile var checkoutText: String = ""
        private set

    /**
     * The branch this chat works on: [cwd]'s branch when its last message went out or its last turn ended, and whenever
     * the branch is checked while the chat is [busy] ([observeBranch]), so a branch Claude switches to or creates is
     * the chat's. Null until the chat has sent a message (or was restored with one), and kept as it was while HEAD is
     * detached or a new worktree's folder is not known yet. Saved with the open chats.
     */
    @Volatile var homeBranch: String? = spec.homeBranch
        private set

    /** The branch bar the page shows, kept for a page that attaches later; see [showBranchBar]. */
    @Volatile var branchBar: BranchBar? = null
        private set

    /** The checkout's branch as the page shows it, kept for a page that attaches later; see [observeBranch]. */
    @Volatile var shownBranch: String? = null
        private set

    /**
     * The text in the message box not sent yet, as the page last reported it: given back to a reloaded page, and kept
     * with the open chats so it survives a restart. Empty once the message is sent.
     */
    @Volatile var unsentText: String = spec.unsentText.orEmpty()

    /**
     * True from [pause] until the next message goes out ([resume] sends one): the chat shows Resume. Kept with the open
     * chats, so a chat paused when the IDE closed still offers Resume when it opens again.
     */
    @Volatile var paused: Boolean = spec.paused
        private set

    /** What this chat's message box recalls with Up and Down: its own sent messages, starting with the resumed ones. */
    val promptHistory = PromptHistory(userTexts(history))

    /** True while a turn is running or waiting for the user, or background agents are working. */
    val busy: Boolean get() = synchronized(activityLock) { sessionActivity != null }

    /** True while the chat waits for the user: a question to answer, a tool to allow, or a held message to send or discard. */
    val waiting: Boolean get() = held.isNotEmpty() || synchronized(activityLock) { sessionActivity == Activity.Waiting }

    /**
     * Why this chat wants the computer kept awake: its agent works without waiting for the user, or Remote Control is on
     * (or still turning off). See `SleepGuard`.
     */
    val awakeNeed: AwakeNeed
        get() = AwakeNeed(working = working, remoteControl = remoteControl?.reachable == true)

    /** True while the agent works: busy, but not waiting for the user. */
    private val working: Boolean
        get() = synchronized(activityLock) { sessionActivity.let { it != null && it != Activity.Waiting } }

    /** Tells [onAwakeNeedChanged] the current [awakeNeed], unless the chat is closed and no longer counts. */
    private fun publishAwakeNeed() {
        if (!disposed) onAwakeNeedChanged(awakeNeed)
    }

    /**
     * Called on the CLI reader thread (or the EDT) when [busy] or [waiting] changes; `turnEnded` is true when the chat
     * went from busy to idle.
     */
    @Volatile var onStatusChanged: ((turnEnded: Boolean) -> Unit)? = null

    @Volatile private var contextUsage: ContextUsage? = null
    @Volatile private var modelChoice: ModelChoice? = null
    /** The latest prompt suggestion, kept while the session stays idle (replayed on attach). */
    @Volatile private var suggestion: String? = null
    /** The commands this chat's agent process reported; empty until it does. */
    @Volatile private var commands: List<SlashCommand> = emptyList()
    /** The session's queued messages (replayed on attach). */
    @Volatile private var queued: List<QueuedMessage> = emptyList()
    /** The session's background processes, shown again to a view that attaches. */
    @Volatile private var processes: List<BackgroundProcess> = emptyList()
    @Volatile private var modes: List<Choice> = emptyList()
    /** Remote Control's state as the session last told it; null until it offers it. */
    @Volatile private var remoteControl: RemoteControl? = null
    private val draftNotices = AtomicInteger()

    private val activityLock = Any()
    private var sessionActivity: Activity? = null
    private var shownActivity: Activity? = null
    /** True while sent messages wait for their editor context (written on the EDT, read anywhere). */
    @Volatile private var sendPending = false

    /** Tells the view the activity if it changed: the session's, or Starting while a send waits for its context. */
    private fun publishActivity() {
        synchronized(activityLock) {
            val session = sessionActivity
            val now = if (sendPending && (session == null || session is Activity.Agents)) Activity.Starting else session
            if (now == shownActivity) return
            shownActivity = now
            view?.activity(now)
        }
    }

    /** Whether the chat is busy, and whether it waits for the user, while [this] is its activity. */
    private fun Activity?.status() = (this != null) to (this == Activity.Waiting)

    private val listener = object : ChatListener {
        override fun onActivity(activity: Activity?) {
            val was = synchronized(activityLock) { sessionActivity.also { sessionActivity = activity } }
            publishActivity()
            if (was.status() != activity.status()) {
                onStatusChanged?.invoke(was != null && activity == null)
                publishAwakeNeed()
                workChanged()
            }
        }

        override fun onContext(usage: ContextUsage) {
            if (usage == contextUsage) return
            contextUsage = usage
            view?.context(usage)
        }

        override fun onModel(choice: ModelChoice) {
            if (agent.native) modelCatalog.remember(choice, pickedNothing = session.setup.let { it.model == null && it.effort == null })
            if (choice == modelChoice) return
            modelChoice = choice
            view?.model(choice)
        }

        override fun onSuggestion(text: String) {
            suggestion = text
            view?.suggestion(text)
        }

        override fun onCommands(commands: List<SlashCommand>) {
            this@Chat.commands = commands
            commandCatalog.remember(agent, commands)
            view?.commands(commands)
        }

        override fun onModes(modes: List<Choice>) {
            this@Chat.modes = modes
            view?.modes(modes)
        }

        override fun onPaused(paused: Boolean) = showPaused(paused)

        override fun onQueue(messages: List<QueuedMessage>) {
            queued = messages
            view?.queue(messages)
        }

        override fun onProcesses(processes: List<BackgroundProcess>) {
            this@Chat.processes = processes
            view?.processes(processes)
        }

        override fun onRemoteControl(state: RemoteControl) {
            if (state == remoteControl) return
            remoteControl = state
            view?.remoteControl(state)
            publishAwakeNeed()
        }

        /** Their text goes back into the message box, so a stopped turn loses nothing the user typed (images aside). */
        override fun onDropped(messages: List<QueuedMessage>) {
            val text = messages.map { it.text }.filter { it.isNotBlank() }.joinToString("\n\n")
            if (text.isNotEmpty()) insert(text)
        }

        /**
         * Every UserText reported here is a message going out now (replayed history uses [onHistoryItem]), so the
         * conversation can be rewound to before it; marking the files is IDE work, run off this thread.
         */
        override fun onItem(item: ChatItem) {
            val shown = if (item is ChatItem.UserText && checkpoints != null) item.copy(revertable = true) else item
            val before = keep(shown)
            if (shown is ChatItem.UserText) turnHops = ChatMessages.hopsOf(shown.text)
            view?.item(shown)
            if (agentWorkOf(before) != agentWorkOf(shown)) workChanged()
            if (shown is ChatItem.UserText) checkpoints?.let { c ->
                val settled = idleSince?.let { System.currentTimeMillis() - it >= Checkpoints.SETTLE_MS } == true
                background { c.mark(this@Chat, shown, settled) }
            }
        }

        /**
         * A replayed (ACP) transcript item. A replayed user message can arrive several times as its text grows, so
         * [promptHistory] is rebuilt from the items rather than added to.
         */
        override fun onHistoryItem(item: ChatItem) {
            val all = synchronized(lock) { keep(item); items.values.toList() }
            if (item is ChatItem.UserText) promptHistory.replace(userTexts(all))
            view?.item(item)
        }

        override fun onToolOutput(name: String, content: String) {
            background(Runnable { toolOutput(this@Chat, name, content) })
        }

        override fun onState(state: SessionState, sessionId: String?, mode: PermissionMode?) {
            if (sessionId != null && sessionId != knownSessionId) {
                knownSessionId?.let { old -> onSessionMoved?.invoke(old, sessionId) }
                knownSessionId = sessionId
            }
            if (state != SessionState.IDLE) suggestion = null
            idleSince = if (state == SessionState.IDLE) idleSince ?: System.currentTimeMillis() else null
            val running = state == SessionState.RUNNING || state == SessionState.AWAITING_PERMISSION
            val turnEnded = inTurn && !running
            if (turnEnded) {
                gitNotes?.turnEnded(this@Chat)
                adoptBranch()
            }
            inTurn = running
            saveTitleIfReady()
            view?.state(state, session.modeId)
            if (!this@Chat.agent.native && canMessageNow() != shownCanMessage) view?.let { showAgent(it) }
            val now = cwd
            if (now != knownCwd) {
                knownCwd = now
                onCwdChanged?.invoke()
            }
            val branchMoved = followCheckout()
            if (turnEnded || branchMoved && currentBranch(cwd) != pullRequestBranch) refreshPullRequest()
        }
    }

    /**
     * True from a turn's start until it ends, so the idle state of starting or restarting the session is not taken for a
     * turn's end. Changed with the session lock held.
     */
    private var inTurn = false

    /** The `canMessage` the view was last told, so a change is shown once the session knows it. */
    @Volatile private var shownCanMessage = true

    /** Whether the chat can message others; true while a draft, since the session only knows once it has opened. */
    fun canMessageNow() = !started || session.canMessage

    /** When the session last became idle; null while it is not. Read when a message goes out, see [Checkpoints.mark]. */
    @Volatile private var idleSince: Long? = null
    private var claudeSetup = spec.setup

    @Volatile var agent: Agent = agent
        private set

    /** False while the chat is a draft: no process, and the agent can change. */
    @Volatile var started = false
        private set

    @Volatile var session: AgentSession = newSession(agent)
        private set

    private fun newSession(agent: Agent): AgentSession {
        modes = if (agent.native) CLAUDE_MODES else emptyList()
        return agent.acp?.let { acpSession(it, listener) }
            ?: ChatSession(connector, listener, spec.cwd, spec.resumeId, claudeSetup, spec.worktree, log, ide, background, resumeAnchor, WorkingTrees())
    }

    /** Shows a Claude draft the catalog's model once it knows one; unsubscribed on [start] or [dispose]. */
    private val unsubscribeModels = modelCatalog.subscribe(::showDraftModel)

    init {
        wantModels(agent)
    }

    /** Asks the catalog to find Claude's defaults when a new draft runs Claude; a resumed chat's own process reports them. */
    private fun wantModels(agent: Agent) {
        if (agent.native && spec.resumeId == null) modelCatalog.want()
    }

    private fun showDraftModel() {
        draftModel()?.let { view?.model(it) }
    }

    /**
     * What a Claude draft's model chip shows before its process reports: the catalog's defaults, with the model and
     * effort picked in the draft. Null once started, for another agent, and while the catalog knows nothing.
     */
    private fun draftModel(): ModelChoice? {
        if (started || !agent.native) return null
        val setup = session.setup
        return modelCatalog.preview(setup.model, setup.effort)
    }

    /** Runs [value] (a model option's value) from now on; a draft shows the pick at once, as it has no process to confirm it. */
    fun setModel(value: String) {
        session.setModel(value)
        showDraftModel()
    }

    /** Runs at effort [level] from now on; shown at once in a draft, like [setModel]. */
    fun setEffort(level: String) {
        session.setEffort(level)
        showDraftModel()
    }

    private val predictedCwd: String? = spec.worktree?.let { "${spec.cwd.trimEnd('/')}/.claude/worktrees/$it" }

    /**
     * Absolute folder claude works in. For a new worktree this is the predicted `.claude/worktrees/<name>` until
     * system/init (which arrives only after the first message) reports the real one.
     */
    val cwd: String get() = if (session.cwdReported) session.cwd else predictedCwd ?: session.cwd

    val title: String get() = customTitle ?: defaultName

    /** The name shown while the user has given none; starts as the constructor's and follows the checkout ([followCheckout]). */
    @Volatile private var defaultName: String = defaultName

    /**
     * The branch [cwd] was last seen on; null while unknown (detached, or a new worktree whose folder system/init has
     * not yet reported). A branch first seen after null counts as a move.
     */
    @Volatile private var knownBranch: String? = if (cwdIsGuess) null else currentBranch(cwd)

    /** What [cwd]'s checkout was last called ([checkoutName]); null while unknown, so the first name seen counts as a move. */
    @Volatile private var knownCheckoutName: String? = if (cwdIsGuess) null else checkoutName(cwd)

    /** True while [cwd] is a new worktree's predicted folder, whose lookups would find the project's checkout instead. */
    private val cwdIsGuess: Boolean get() = predictedCwd != null && !session.cwdReported

    /**
     * Names the chat after its checkout when what that is called changed: a worktree's folder name while the chat works
     * in a linked worktree, whatever branch it is on there, otherwise the branch it created or switched to. So a chat
     * that moves into a worktree takes the worktree's name. The default name changes even when the user named the
     * chat, so clearing that name shows the current one; only an unnamed chat's [title] changes. Detached HEAD outside
     * a worktree keeps the name. Checked only when this chat's session changes state, so an idle chat on the same
     * checkout catches up with its next turn. Session lock held. Returns whether the branch moved.
     */
    private fun followCheckout(): Boolean {
        if (cwdIsGuess) return false
        val branch = currentBranch(cwd)
        val branchMoved = branch != null && branch != knownBranch
        if (branchMoved) knownBranch = branch
        val name = checkoutName(cwd)
        if (name != null && name != knownCheckoutName) {
            knownCheckoutName = name
            renameDefault(numberedName(name))
        }
        return branchMoved
    }

    /** Makes [name] the default name, telling [onTitleChanged] when that changes the [title]. */
    private fun renameDefault(name: String) {
        if (name == defaultName) return
        defaultName = name
        if (customTitle == null) onTitleChanged?.invoke()
    }

    /** Renames the chat; a blank [name] restores the default. The name is saved with the session, now or once it has an id. EDT. */
    fun rename(name: String) {
        val clean = ChatNames.clean(name)
        if (clean == customTitle) return
        customTitle = clean
        onTitleChanged?.invoke()
        titleUnsaved.set(true)
        saveTitleIfReady()
    }

    /**
     * Marks the session archived (hidden from the resume list until resumed from the archived list); the caller closes
     * the chat. False before a session exists or when its agent does not use Claude's archive. EDT.
     */
    fun archive(): Boolean {
        if (!agent.native || session.sessionId == null) return false
        archived = true
        titleUnsaved.set(true)
        saveTitleIfReady()
        return true
    }

    /**
     * Saves an unsaved name once the session has an id (a new chat gets one with its first message). Any thread. The
     * write reads the name when it runs, under [titleWriteLock], so the last write is always the latest name.
     */
    private fun saveTitleIfReady() {
        if (!agent.native) return
        val save = saveTitle ?: return
        val id = session.sessionId ?: return
        if (!titleUnsaved.getAndSet(false)) return
        val folder = cwd
        background { synchronized(titleWriteLock) { save(folder, id, customTitle.orEmpty(), archived) } }
    }

    /** Starts the agent's process. A resumed chat starts when it opens, a new one with its first message. EDT. */
    fun start() {
        if (started) return
        started = true
        unsubscribeModels()
        knownCwd = cwd
        session.start()
        view?.let(::showAgent)
    }

    /** Runs [id] instead in this draft; false once started or when it is not offered. Starts no process. EDT. */
    fun selectAgent(id: String): Boolean {
        val chosen = agents.firstOrNull { it.id == id }
        if (chosen == null || started) return false
        if (chosen != agent) {
            if (agent.native) claudeSetup = session.setup
            agent = chosen
            session = newSession(chosen)
        }
        wantModels(chosen)
        onAgentSelected(chosen)
        view?.let(::showAgent)
        return true
    }

    private fun showAgent(view: SessionView) {
        shownCanMessage = canMessageNow()
        view.agent(agents, agent, started, shownCanMessage)
        view.modes(modes)
        view.state(session.state, session.modeId)
        commands.ifEmpty { commandCatalog.commandsOf(agent) }.takeIf { it.isNotEmpty() }?.let(view::commands)
        (modelChoice ?: draftModel())?.let(view::model)
        view.pause(session.pausable, paused)
    }

    private fun showPaused(now: Boolean) {
        if (paused == now) return
        paused = now
        view?.pause(session.pausable, now)
    }

    /** Shows [text] in the chat. A draft numbers its own notices: the session that will run may still change. */
    fun notice(text: String, isError: Boolean = true) {
        if (started) session.notice(text, isError)
        else listener.onItem(ChatItem.Notice("draft-notice-${draftNotices.incrementAndGet()}", text, isError))
    }

    /** EDT only. */
    fun attach(view: SessionView) {
        this.view = view
        view.reset(synchronized(lock) { items.values.toList() })
        showAgent(view)
        synchronized(activityLock) { shownActivity }?.let(view::activity)
        checkoutText.takeIf { it.isNotEmpty() }?.let(view::checkout)
        branchBar?.let(view::branchBar)
        shownBranch?.let(view::branch)
        pullRequest?.let(view::pullRequest)
        contextUsage?.let(view::context)
        suggestion?.let(view::suggestion)
        queued.takeIf { it.isNotEmpty() }?.let(view::queue)
        processes.takeIf { it.isNotEmpty() }?.let(view::processes)
        remoteControl?.let(view::remoteControl)
        held.takeIf { it.isNotEmpty() }?.let(view::held)
        synchronized(lock) { pendingInsert.also { pendingInsert = null } }?.let(view::insert)
    }

    fun detach(view: SessionView) {
        if (this.view === view) this.view = null
    }

    fun insert(text: String) {
        val v = view
        if (v != null) v.insert(text) else synchronized(lock) { pendingInsert = text }
    }

    /** The pull request for [cwd]'s branch, as last looked up ([refreshPullRequest]); null for none. */
    @Volatile var pullRequest: PullRequest? = null
        private set

    /** Counts lookups, so only the latest one's answer is shown. */
    private val pullRequestLookups = AtomicInteger()
    private val pullRequestLock = Any()

    /**
     * The branch the latest [refreshPullRequest] looked up. A branch move, seen by the session or by [observeBranch],
     * looks up again only when the checkout has left it, so each move is looked up once.
     */
    @Volatile private var pullRequestBranch: String? = null

    /**
     * Looks up the pull request for [branch], [cwd]'s branch, in the background and shows it when it changed; a failed
     * lookup keeps what is shown and is tried again later ([lookUpPullRequest]). Outside a branch (detached, not a
     * repository) there is none to look up. Called when the chat opens, when a turn ends (Claude may have opened one) and when the branch changes, whether seen by the
     * session ([followCheckout]) or by the [BranchGuard][tether.ide.BranchGuard] ([observeBranch]). Any thread; returns
     * at once.
     */
    fun refreshPullRequest(branch: String? = currentBranch(cwd)) {
        if (findPullRequest == null || cwdIsGuess) return
        val dir = cwd
        val lookup = pullRequestLookups.incrementAndGet()
        pullRequestBranch = branch
        if (branch == null) {
            show(lookup, null)
            return
        }
        background { lookUpPullRequest(lookup, dir, branch, attempt = 0) }
    }

    /**
     * Asks [findPullRequest] for [branch]'s pull request and shows the answer. When GitHub does not answer (offline,
     * slow, just after waking), asks again through [retryLater] after a longer wait each time, up to
     * [PULL_REQUEST_RETRIES] times, unless a later lookup has started or the chat was disposed (which counts as one)
     * by then. Blocks: call it through [background].
     */
    private fun lookUpPullRequest(lookup: Int, dir: String, branch: String, attempt: Int) {
        val find = findPullRequest ?: return
        if (lookup != pullRequestLookups.get()) return
        when (val result = find(dir, branch)) {
            is PullRequestLookup.Found -> show(lookup, result.pullRequest)
            PullRequestLookup.None -> show(lookup, null)
            PullRequestLookup.Failed -> {
                val retry = retryLater ?: return
                if (attempt >= PULL_REQUEST_RETRIES) return
                retry(pullRequestRetryDelay(attempt)) {
                    background { lookUpPullRequest(lookup, dir, branch, attempt + 1) }
                }
            }
        }
    }

    /** Shows [found] unless a later lookup ([pullRequestLookups]) has started since [lookup]. */
    private fun show(lookup: Int, found: PullRequest?) {
        synchronized(pullRequestLock) {
            if (lookup != pullRequestLookups.get() || found == pullRequest) return
            pullRequest = found
            view?.pullRequest(found)
        }
    }

    /** Shows [bar] on the page, or hides it for null. EDT. */
    fun showBranchBar(bar: BranchBar?) {
        if (bar == branchBar) return
        branchBar = bar
        view?.branchBar(bar)
    }

    /**
     * The checkout is on [branch] now (null: detached HEAD or no repository). Shows it on the page and, while the chat
     * is [busy] (a turn, a question waiting for the user, or background agents), makes it the chat's [homeBranch]: a
     * move during its work is taken as its own. Looks up the pull request again when the branch is not the one last
     * looked up for. A new worktree's predicted folder belongs to another checkout, so nothing is shown or taken for
     * it. EDT.
     */
    fun observeBranch(branch: String?) {
        val shown = branch.takeUnless { cwdIsGuess }
        if (busy) adoptBranch(shown)
        if (shown != pullRequestBranch) refreshPullRequest(shown)
        if (shown == shownBranch) return
        shownBranch = shown
        view?.branch(shown)
    }

    /** Makes [branch] this chat's [homeBranch]; null (detached HEAD) and a predicted worktree folder keep it. Any thread. */
    private fun adoptBranch(branch: String? = currentBranch(cwd)) {
        if (cwdIsGuess) return
        branch?.let { homeBranch = it }
    }

    fun showCheckout(text: String) {
        if (text == checkoutText) return
        checkoutText = text
        view?.checkout(text)
    }

    /** The formatted editor context, or null when there is none or capturing it failed (a failure must never block sending). */
    private fun captureContext(format: (EditorContext) -> String): String? = try {
        editorContext(this)?.let(format)
    } catch (e: Exception) {
        if (e is ProcessCanceledException || e is ControlFlowException) throw e
        logger<Chat>().warn("Editor context capture failed; going on without it", e)
        null
    }

    /** Images and file references waiting above this chat's message box; [send] takes them out. EDT only. */
    val attachments = PendingAttachments()

    /** This chat's images on disk, for opening in the editor: attachments are written as they are prepared. Deleted when the chat is disposed. */
    val imageFiles = ImageFiles()

    /** A message on its way out. [bare] goes out without any note, as a slash command must start the message. */
    private class Outgoing(
        val text: String,
        val edits: String?,
        val images: List<ImageAttachment>,
        val files: List<FileAttachment>,
        val bare: Boolean,
        val withContext: Boolean = true,
    ) {
        /** Whether [git] was looked up; the git note comes before the editor context. */
        var gitResolved = false
        var git: String? = null
    }

    /**
     * The git note a slash command took but could not carry, for the next message that can. It is still taken, since the
     * command's turn ending makes git's state then the known one. EDT only.
     */
    private var heldGitNote: String? = null

    /** Messages waiting for their git note and editor context, oldest first; only the head resolves, so order is kept. EDT only. */
    private val outbox = ArrayDeque<Outgoing>()
    private var resolving = false
    @Volatile private var disposed = false

    /**
     * EDT only (the edit note saves documents, the context reads the editor). Ignored while the session is dead.
     * The first message starts the agent; if that fails at once, [text] goes back into the message box.
     * Claude gets the edit note, then the git note, then the editor-context note, then the [AttachedFiles] note naming
     * the [attachments] that are files, then [text], then the images; the chat shows [text] under the images'
     * thumbnails and the attached files. Image bytes are dropped once the line is written to the CLI; each image's
     * [ImageAttachment.file] stays for opening it in the editor.
     * A slash command ([SlashCommands.isInvocation]) gets no notes, since anything before it would turn it into an
     * ordinary prompt; its edit and git notes go with the next message instead, which gets its own editor context. Its
     * attached files' paths are added to its arguments instead.
     * The edit note is taken now. The git note is read in the background, and when the symbol at the caret is not cached
     * it is looked up there too: the message goes out (and its bubble appears) once both are back, behind any earlier
     * message still waiting.
     */
    fun send(text: String, attachments: List<Attachment> = emptyList()) {
        if (session.state == SessionState.DEAD) return
        if (text.isBlank() && attachments.isEmpty()) return
        showPaused(false)
        if (!started) {
            start()
            if (session.state == SessionState.DEAD) return insert(text)
        }
        adoptBranch()
        val bare = SlashCommands.isInvocation(text)
        val edits = if (bare) null else editNote(this)
        outbox += Outgoing(text, edits, attachments.filterIsInstance<ImageAttachment>(), attachments.filterIsInstance<FileAttachment>(), bare)
        pump()
    }

    /**
     * Sends [text] from chat [from] as this chat's next message, [hops] chat-to-chat hops from the user (see
     * [ChatMessages]). Goes through the same queue as a typed message, with the edit and git notes but no editor
     * context, since it isn't from the user. Starts the chat when it is a draft. Returns false, and does nothing, when
     * the chat is dead or fails to start, so the message wasn't accepted. EDT only.
     */
    fun receive(from: ChatRef, text: String, hops: Int): Boolean {
        if (session.state == SessionState.DEAD) return false
        if (!started) {
            start()
            if (session.state == SessionState.DEAD) return false
        }
        outbox += Outgoing(ChatMessages.compose(from, hops, text), editNote(this), emptyList(), emptyList(), bare = false, withContext = false)
        pump()
        return true
    }

    /** Holds [text] for chat [to] until the user sends or discards it; the chat waits for the user meanwhile. Any thread. */
    fun hold(to: ChatRef, text: String) = changeHeld { it + HeldMessage("held-${++heldSeq}", to, text) }

    /** Removes and returns held message [id], for sending; null when it isn't held. Any thread. */
    fun takeHeld(id: String): HeldMessage? {
        var taken: HeldMessage? = null
        changeHeld { list -> list.filterNot { (it.id == id).also { match -> if (match) taken = it } } }
        return taken
    }

    /** Drops held message [id]. Any thread. */
    fun discardHeld(id: String) {
        changeHeld { list -> list.filterNot { it.id == id } }
    }

    /** Applies [change] to the held messages and tells the view and the watchers when they changed. */
    private fun changeHeld(change: (List<HeldMessage>) -> List<HeldMessage>) {
        synchronized(heldLock) {
            val next = change(heldMessages)
            if (next == heldMessages) return
            heldMessages = next
            view?.held(next)
        }
        onStatusChanged?.invoke(false)
        workChanged()
    }

    private fun pump() {
        try {
            drain()
        } finally {
            sendPending = outbox.isNotEmpty()
            publishActivity()
        }
    }

    private fun drain() {
        while (!resolving) {
            val next = outbox.firstOrNull() ?: return
            if (!next.gitResolved) {
                val notes = gitNotes?.takeIf { session.state == SessionState.IDLE }
                val resolved = notes == null || await(next, "Git note", { done -> notes.note(this, done) }) {
                    next.git = it
                    next.gitResolved = true
                }
                if (notes == null) next.gitResolved = true
                if (!resolved) return
                continue
            }
            if (next.bare) {
                outbox.removeFirst()
                heldGitNote = joinNotes(heldGitNote, next.git)
                deliver(next, null)
                continue
            }
            val resolve = resolveContext
            if (resolve == null || !next.withContext) {
                outbox.removeFirst()
                deliver(next, if (next.withContext) captureContext(ContextNotes::note) else null)
                continue
            }
            val sent = await(next, "Editor context capture", { done -> resolve(this) { done(format(it)) } }) { note ->
                outbox.removeFirst()
                deliver(next, note)
            }
            if (!sent) return
        }
    }

    /**
     * Runs [step] for [message], the head of the outbox, and hands its result to [take]: now, returning true, when the
     * step finished before returning; else later on the EDT (while [message] still waits), followed by [pump], returning
     * false. A step that throws counts as finished with null, so a failure never blocks sending.
     */
    private fun await(message: Outgoing, what: String, step: ((String?) -> Unit) -> Unit, take: (String?) -> Unit): Boolean {
        resolving = true
        var inline = true
        var finished = false
        var result: String? = null
        val done = done@{ value: String? ->
            if (finished) return@done
            finished = true
            if (inline) {
                result = value
            } else if (stillWaiting(message)) {
                resolving = false
                take(value)
                pump()
            }
        }
        try {
            step(done)
        } catch (e: Exception) {
            if (e is ProcessCanceledException || e is ControlFlowException) throw e
            logger<Chat>().warn("$what failed; going on without it", e)
            finished = true
        }
        inline = false
        if (!finished) return false
        resolving = false
        take(result)
        return true
    }

    /** False once the outbox was cleared under [message]: the chat was closed or the turn interrupted meanwhile. */
    private fun stillWaiting(message: Outgoing): Boolean = !disposed && outbox.firstOrNull() === message

    private fun format(context: EditorContext?): String? = try {
        context?.let(ContextNotes::note)
    } catch (e: Exception) {
        if (e is ProcessCanceledException || e is ControlFlowException) throw e
        null
    }

    /** Sends [message] with its notes and [context] before it, or with none when it is [Outgoing.bare]. */
    private fun deliver(message: Outgoing, context: String?) {
        if (disposed || session.state == SessionState.DEAD) return
        val paths = message.files.map { it.path }
        val text = if (message.bare) withArguments(message.text, paths) else message.text
        val prefix = if (message.bare) null else joinNotes(message.edits, heldGitNote, message.git, context, AttachedFiles.note(paths)).also { heldGitNote = null }
        session.send(
            text,
            prefix,
            message.images.map { it.image },
            message.images.map { it.thumb },
            message.images.map { it.file },
            paths,
        )
    }

    /**
     * Slash command [text] with [paths] added as arguments. A path holding a space, a tab, a quote or a backslash goes
     * in double quotes, with its quotes and backslashes escaped.
     */
    private fun withArguments(text: String, paths: List<String>): String =
        (listOf(text.trimEnd()) + paths.map(::argument)).joinToString(" ")

    private fun argument(path: String): String =
        if (path.none { it == ' ' || it == '\t' || it == '"' || it == '\\' || it == '\'' }) path
        else "\"" + path.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun joinNotes(vararg notes: String?): String? = notes.filterNotNull().joinToString("\n\n").ifEmpty { null }

    /** Puts queued message [id] back into the message box instead of sending it. */
    fun editQueued(id: String) {
        session.unqueue(id)?.text?.let { ChatMessages.parse(it)?.body ?: it }?.takeIf { it.isNotBlank() }?.let(::insert)
    }

    /** Reverts the files, the conversation or both to before message [itemId], as the user picks. EDT. */
    fun revertTo(itemId: String) {
        val item = synchronized(lock) { items[itemId] } as? ChatItem.UserText ?: return
        if (!item.revertable) return
        val choice = checkpoints?.revert(this, item, session.canRewindTo(itemId)) ?: return
        if (choice.conversation) rewindTo(item, choice.files)
    }

    /**
     * Claude forgets [item] and what followed; the panel drops them and the message goes back into the input box. What
     * to drop is decided before the rewind, which may add a notice (claude failing to start) that must stay. The fork
     * gets a new session id, so a name the user gave is marked unsaved and saved under it once claude reports it.
     */
    private fun rewindTo(item: ChatItem.UserText, filesReverted: Boolean) {
        val dropped = synchronized(lock) {
            val ids = items.keys.toList()
            val at = ids.indexOf(item.id)
            if (at < 0) null else ids.subList(at, ids.size)
        } ?: return
        if (!session.rewind(item.id)) {
            session.notice(
                if (filesReverted) "The conversation could not be taken back: Claude started working."
                else "Couldn't take the conversation back: Claude started working.")
            return
        }
        val kept = synchronized(lock) {
            dropped.forEach(items::remove)
            items.values.toList()
        }
        view?.reset(kept)
        if (customTitle != null) titleUnsaved.set(true)
        checkpoints?.conversationRewound(this, item, filesReverted)
        item.text.takeIf { it.isNotBlank() }?.let(::insert)
    }

    /** Turns Remote Control on or off; see [AgentSession.setRemoteControl]. */
    fun setRemoteControl(on: Boolean) = session.setRemoteControl(on)

    /** Stops the turn, and drops messages still waiting for their git note or editor context. EDT only. */
    fun interrupt() {
        if (outbox.isNotEmpty()) {
            outbox.clear()
            resolving = false
            sendPending = false
        }
        session.interrupt()
        publishActivity()
    }

    /**
     * Stops the turn but keeps the queued messages, for picking the work up later with [resume]; messages still waiting
     * for their notes go out once the turn has stopped. EDT only.
     */
    fun pause() {
        session.pause()
    }

    /** Asks the agent to carry on with what it was doing when it was paused; the queued messages follow. EDT only. */
    fun resume() {
        if (paused) send(RESUME_PROMPT)
    }

    fun dispose() {
        disposed = true
        pullRequestLookups.incrementAndGet()
        unsubscribeModels()
        outbox.clear()
        sendPending = false
        attachments.clear()
        session.dispose()
        imageFiles.delete()
    }
    private companion object {
        /** What [resume] sends: the turn was cut off mid-task, so the agent is asked to check where it got to. */
        const val RESUME_PROMPT = "Continue where you left off. You were paused partway through, so check how far you got before carrying on."

        val CLAUDE_MODES = PermissionMode.entries.map { Choice(it.cli, it.label) }

        /** The tools that start a subagent; must match `isAgentCall` in `chat.js`. */
        val AGENT_TOOLS = setOf("Agent", "Task")

        /** What [item]'s subagent is doing (its state and the tool it is using) when it is an Agent call the CLI has reported on; null for anything else. */
        fun agentWorkOf(item: ChatItem?): Pair<AgentState, String?>? = (item as? ChatItem.ToolCall)?.agent?.let { it.state to it.lastTool }

        /** How many times a pull request lookup GitHub did not answer is tried again; about 13 minutes in all. */
        const val PULL_REQUEST_RETRIES = 6

        /** The wait before the first retry of a pull request lookup. */
        const val FIRST_PULL_REQUEST_RETRY_MILLIS = 15_000L

        /** The longest wait between retries of a pull request lookup. */
        const val LONGEST_PULL_REQUEST_RETRY_MILLIS = 300_000L

        /**
         * The wait before retry number [attempt] (from 0): [FIRST_PULL_REQUEST_RETRY_MILLIS], doubling each time, at
         * most [LONGEST_PULL_REQUEST_RETRY_MILLIS].
         */
        fun pullRequestRetryDelay(attempt: Int): Long =
            (FIRST_PULL_REQUEST_RETRY_MILLIS shl attempt).coerceAtMost(LONGEST_PULL_REQUEST_RETRY_MILLIS)
    }
}

/** The text of each message the user typed in [items], in order; messages from other chats are left out. */
private fun userTexts(items: Collection<ChatItem>): List<String> = items.filterIsInstance<ChatItem.UserText>().filter { it.from == null }.map { it.text }
