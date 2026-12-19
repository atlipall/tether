package tether.session

import tether.acp.AcpSession
import tether.acp.JsonAcpClient
import tether.cli.ClaudeBinary
import tether.cli.ClaudeCommand
import tether.cli.ClaudeProcess
import tether.cli.CliConnection
import tether.cli.McpEndpoint
import tether.cli.McpServer
import tether.cli.Launch
import tether.cli.PermissionMode
import tether.cli.SessionLaunch
import tether.git.DiffBases
import tether.git.GitWorktrees
import tether.git.PullRequests
import tether.context.EditorContextService
import tether.ide.EditTracker
import tether.ide.GitTracker
import tether.ide.TurnCheckpoints
import tether.ide.tools.ChatIdeHost
import tether.power.SleepGuard
import tether.settings.TetherSettings
import tether.messaging.*
import tether.tickets.TicketHub
import tether.tickets.TicketStore
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.util.EnvironmentUtil
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.execution.ParametersListUtil
import java.io.File
import java.io.FileFilter
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ClaudeNotFoundException : Exception(
    "Claude Code CLI not found. Install it, run `claude` once in a terminal to log in, " +
        "or set its path in Settings > Tools > Tether."
)

/** The project's open chats. Each started chat owns its selected agent's process. */
@Service(Service.Level.PROJECT)
class Chats(private val project: Project) : Disposable, ChatDirectory {
    var connector: (SessionLaunch) -> CliConnection = ::defaultConnect
    /** Starts the configured ACP command in the chat's folder, preserving the agent's own environment. */
    var acpConnector: (List<String>, String) -> CliConnection = ::defaultAcpConnect
    var store: SessionStore = SessionStore.default()
    var worktrees: GitWorktrees = GitWorktrees(projectDir)

    private val chats = CopyOnWriteArrayList<Chat>()
    private val ids = AtomicInteger()
    /** The slash commands each agent last reported, so a new chat can offer them before it starts. */
    internal val commandCatalog = CommandCatalog()
    /** Starts the process a [ModelProbe] asks; the real claude unless a test replaces it. */
    var probeConnector: (SessionLaunch) -> CliConnection = ::defaultConnect
    /** What Claude runs by default, so a new chat can show its model and effort before it starts. */
    internal val modelCatalog = ModelCatalog {
        ModelProbe({ probeConnector(it) }, projectDir) { AppExecutorUtil.getAppScheduledExecutorService().schedule(it, PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
    }

    val projectDir: String get() = project.basePath ?: System.getProperty("user.home")

    /**
     * Looked up now, like [context] and [checkpoints]: services must not be looked up while the project is being
     * disposed, which is when [close] runs. Getting it also starts recording saves before the first message.
     */
    private val tracker = EditTracker.getInstance(project)
    /** Cached like [tracker]; getting it also starts tracking the focused editor. */
    private val context = EditorContextService.getInstance(project)
    /** Cached like [tracker]. */
    private val checkpoints = TurnCheckpoints.getInstance(project)
    /** Cached like [tracker]. */
    private val git = GitTracker.getInstance(project)
    private val pullRequests = PullRequests()
    /** Cached like [tracker]. */
    private val tickets = TicketHub.getInstance(project)
    /** What stops [TicketHub] following each open chat, by chat id; called when the chat closes. */
    private val ticketWatches = ConcurrentHashMap<Int, () -> Unit>()
    /** The chat tools' HTTP endpoint of each ACP chat that asked for one, by chat id; revoked when the chat closes. */
    private val endpoints = ConcurrentHashMap<Int, McpEndpoint>()

    fun all(): List<Chat> = chats.toList()

    /** The open chat whose [Chat.ref] id is [id] (`c<n>`); null when none is. */
    fun byRef(id: String): Chat? = chats.firstOrNull { it.ref.id == id }

    override fun others(caller: Int): List<ChatSummary> = chats.filter { it.id != caller }.map(::summary)

    override fun find(caller: Int, query: String): Lookup {
        val self = chats.firstOrNull { it.id == caller } ?: return Lookup.Missing("This chat is closed.")
        return when (val r = ChatLookup.resolve(query, self.ref, chats.map { it.ref })) {
            is Resolution.None -> Lookup.Missing(r.reason)
            is Resolution.One -> byRef(r.ref.id)?.let { Lookup.Found(summary(it), it.items()) } ?: Lookup.Missing("That chat just closed.")
        }
    }

    override fun send(caller: Int, query: String, text: String): Delivery {
        val from = chats.firstOrNull { it.id == caller } ?: return Delivery.Missing("This chat is closed.")
        val to = when (val r = ChatLookup.resolve(query, from.ref, chats.map { it.ref })) {
            is Resolution.None -> return Delivery.Missing(r.reason)
            is Resolution.One -> byRef(r.ref.id) ?: return Delivery.Missing("That chat just closed.")
        }
        val hops = from.turnHops + 1
        if (hops > ChatMessages.MAX_HOPS) {
            from.hold(to.ref, text)
            return Delivery.Held(to.ref)
        }
        return deliver(from.ref, to, text, hops)
    }

    /** Sends held message [id] of [from] to its chat with 0 hops, as the user let it go; a notice when that chat closed. EDT. */
    fun sendHeld(from: Chat, id: String) {
        val message = from.takeHeld(id) ?: return
        val to = byRef(message.to.id) ?: return from.notice("\"${message.to.name}\" was closed, so the message wasn't sent.")
        (deliver(from.ref, to, message.text, hops = 0) as? Delivery.Missing)?.let { from.notice(it.reason) }
    }

    /**
     * Hands [text] to [to] on the EDT, waiting for it; says whether it starts now or waits behind a running turn, or
     * that [to] has stopped and didn't take it.
     */
    private fun deliver(from: ChatRef, to: Chat, text: String, hops: Int): Delivery {
        var busy = false
        var accepted = false
        ApplicationManager.getApplication().invokeAndWait({
            busy = to.busy
            accepted = to.receive(from, text, hops)
        }, ModalityState.any())
        if (!accepted) return Delivery.Missing("\"${to.ref.name}\" has stopped, so the message wasn't delivered.")
        return if (busy) Delivery.Queued(to.ref) else Delivery.Sent(to.ref)
    }

    /** [chat] as other chats see it. */
    private fun summary(chat: Chat): ChatSummary = ChatSummary(
        ref = chat.ref,
        agent = chat.agent.name,
        status = when {
            !chat.started -> ChatStatus.NOT_STARTED
            chat.waiting -> ChatStatus.WAITING
            chat.busy -> ChatStatus.WORKING
            else -> ChatStatus.IDLE
        },
        folder = chat.cwd,
        branch = chat.shownBranch ?: chat.homeBranch,
        ticket = chat.session.sessionId?.let { id -> TicketStore.getInstance(project).read { it.current(id)?.displayId } },
        canReply = chat.canMessageNow(),
    )

    fun mainSpec(): ChatSpec = ChatSpec.inProject(projectDir)

    /**
     * The sessions that were open when the project last closed (see [OpenChats]), each read and ready to [open]; skips
     * any whose folder or Claude transcript is gone, that was archived since, or that can't be read (logged). ACP
     * sessions load their own history when opened, and are skipped when their agent is no longer configured. Off EDT.
     */
    fun restorable(): List<Pair<ChatSpec, Transcript>> = OpenChats.getInstance(project).saved().mapNotNull { saved ->
        val (id, cwd, setup) = saved
        if (!File(cwd).isDirectory) return@mapNotNull null
        if (!Agent.isNative(saved.agentId)) {
            if (configuredAgents().none { it.id == saved.agentId }) {
                LOG.warn("Couldn't reopen session $id: agent ${saved.agentId} is not configured")
                return@mapNotNull null
            }
            val spec = ChatSpec(ChatNames.folderLabel(cwd, projectDir), cwd, resumeId = id,
                title = saved.title, agentId = saved.agentId, agentMode = saved.agentMode, unsentText = saved.unsentText, homeBranch = saved.branch)
            return@mapNotNull spec to Transcript(emptyList(), null, null, null)
        }
        try {
            val transcript = store.read(cwd, id)
            if (transcript.summary == null) LOG.warn("Couldn't reopen session $id: no transcript with a message for it in $cwd")
            transcript.summary?.takeUnless { it.archived }?.let { ChatSpec.resume(projectDir, it).copy(setup = setup, unsentText = saved.unsentText, homeBranch = saved.branch, paused = saved.paused) to transcript }
        } catch (e: Exception) {
            if (e is ControlFlowException) throw e
            LOG.warn("Couldn't read session $id to reopen it", e)
            null
        }
    }

    /**
     * [spec]'s native transcript as [open] needs it; null for a new chat or an ACP session, which replays its own history.
     * Reads the whole native transcript: off the EDT if it can.
     */
    fun read(spec: ChatSpec): Transcript? =
        if (!Agent.isNative(spec.agentId)) null
        else spec.resumeId?.let { store.read(spec.cwd, it) }

    private fun configuredAgents(): List<Agent> {
        val command = ParametersListUtil.parse(TetherSettings.getInstance().state.acpCommand.orEmpty())
        return listOfNotNull(Agent.CLAUDE, command.takeIf { it.isNotEmpty() }?.let(Agent::acp))
    }

    /**
     * Creates a draft; only a resumed session starts immediately. Its history is [resumed] when already [read], or
     * replayed by the ACP agent. The IDE host asks for the folder only once the chat runs. EDT.
     */
    fun open(spec: ChatSpec, resumed: Transcript? = read(spec)): Chat {
        val history = resumed?.items.orEmpty()
        val started = spec.copy(setup = spec.setup.copy(mode = spec.setup.mode ?: defaultMode()))
        val agents = if (spec.worktree == null) configuredAgents() else listOf(Agent.CLAUDE)
        val settings = TetherSettings.getInstance().state
        val requested = spec.agentId ?: if (spec.resumeId != null) Agent.CLAUDE.id else settings.lastAgent
        val agent = agents.firstOrNull { it.id == requested }
            ?: if (spec.agentId != null) error("Agent ${spec.agentId} is not configured.") else Agent.CLAUDE
        lateinit var chat: Chat
        val ide = ChatIdeHost(project, projectDir, cwd = { chat.cwd }, sessionId = { chat.session.sessionId }, chatId = { chat.id })
        chat = Chat(
            id = ids.incrementAndGet(),
            spec = started,
            history = history,
            resumeAnchor = resumed?.lastAssistantUuid,
            connector = connector,
            editNote = { c -> listOfNotNull(checkpoints.consumeNote(c.id), tracker.consumeNote(c.id, c.cwd), tickets.note(c)).joinToString("\n\n").ifEmpty { null } },
            editorContext = { c -> if (TetherSettings.getInstance().state.attachEditorContext) context.contextFor(c.cwd) else null },
            resolveContext = { c, done ->
                if (TetherSettings.getInstance().state.attachEditorContext) context.resolve(c.cwd, done) else done(null)
            },
            gitNotes = git,
            log = { LOG.info(it) },
            startedAt = if (spec.resumeId == null) System.currentTimeMillis() else resumed?.startedAt,
            ide = ide,
            checkpoints = checkpoints,
            background = { AppExecutorUtil.getAppExecutorService().execute(it) },
            defaultName = nameAmongOthers(ChatNames.branchLabel(spec)),
            saveTitle = ::saveTitle,
            numberedName = { name -> nameAmongOthers(name, chat) },
            checkoutName = { dir -> ChatNames.checkoutName(dir, projectDir) },
            agents = agents,
            agent = agent,
            acpSession = { command, listener ->
                AcpSession({ JsonAcpClient(acpConnector(command, spec.cwd)) }, listener, spec.cwd,
                    Agent.acp(command).name, { LOG.info(it) }, resumeId = spec.resumeId, mode = spec.agentMode,
                    mcp = { chatToolsEndpoint(chat, ide) })
            },
            onAgentSelected = { settings.lastAgent = it.id },
            commandCatalog = commandCatalog,
            modelCatalog = modelCatalog,
            findPullRequest = pullRequests::find,
            retryLater = { delay, task -> AppExecutorUtil.getAppScheduledExecutorService().schedule(task, delay, TimeUnit.MILLISECONDS) },
            onAwakeNeedChanged = { need -> SleepGuard.getInstance().update(chat, need) },
            toolOutput = { c, name, content -> tickets.toolOutput(c, name, content) },
        )
        tracker.register(chat.id)
        git.settle(chat.id, chat.cwd)
        chats += chat
        ticketWatches[chat.id] = tickets.attach(chat)
        recordStartCommit(chat, spec)
        chat.refreshPullRequest()
        if (spec.resumeId != null) chat.start()
        return chat
    }

    /** [label], numbered past the titles of the open chats other than [self] (see [ChatNames.defaultName]). Any thread. */
    private fun nameAmongOthers(label: String, self: Chat? = null): String =
        ChatNames.defaultName(label, chats.filter { it !== self }.map { it.title })

    /**
     * Records HEAD as the diff base of a new chat in an existing checkout, off the EDT. A resumed session started
     * earlier: its base is found from [Chat.startedAt]. A new worktree is a branch, diffed against main.
     */
    private fun recordStartCommit(chat: Chat, spec: ChatSpec) {
        if (spec.resumeId != null || spec.worktree != null) return
        AppExecutorUtil.getAppExecutorService().execute { chat.startCommit = DiffBases().head(spec.cwd) }
    }

    /** The chat tools' HTTP endpoint for [chat], registered on first use; null once the chat is closed, so no token outlives it. */
    private fun chatToolsEndpoint(chat: Chat, ide: ChatIdeHost): McpEndpoint? {
        if (chat !in chats) return null
        return endpoints.getOrPut(chat.id) { ChatToolServer.getInstance().register(McpServer(IDE_SERVER, ide.chatTools())) }
    }

    /** Stops the chat's process. Its transcript stays on disk. */
    fun close(chat: Chat) {
        if (chats.remove(chat)) {
            chat.dispose()
            SleepGuard.getInstance().forget(chat)
            tracker.forget(chat.id)
            checkpoints.forget(chat.id)
            git.forget(chat.id)
            ticketWatches.remove(chat.id)?.invoke()
            endpoints.remove(chat.id)?.let(ChatToolServer.getInstance()::unregister)
        }
    }

    fun closeAll() = all().forEach(::close)

    /** Takes [session] out of the archive, keeping its name. Off the EDT (writes its transcript). */
    fun unarchive(session: SessionSummary) {
        saveTitle(session.folder, session.id, session.customTitle.orEmpty(), archived = false)
    }

    /**
     * The past sessions of the project and its worktrees that are not archived and not open in a tab: what
     * [archiveAll] would archive. Off the EDT (runs git, reads every transcript).
     */
    fun archivable(): List<SessionSummary> {
        val open = openSessionIds(Agent.CLAUDE.id)
        return pastSessions(limit = Int.MAX_VALUE).filterNot { it.id in open }
    }

    /**
     * The past sessions of the project and its worktrees, newest first, or with [archived] the archived ones. Off the
     * EDT (runs git, reads every transcript).
     */
    fun pastSessions(archived: Boolean = false, limit: Int = SessionStore.LIST_LIMIT): List<SessionSummary> =
        store.listAll(worktrees.knownFolders(worktrees.list()), archived = archived, limit = limit)

    /**
     * Archives [sessions], keeping their names, except any opened in a tab since they were listed: its chat would
     * still be live, and archiving it would only hide it from the next restart. Returns how many were archived (a
     * transcript that can't be written is logged and not counted). Off the EDT (writes the transcripts).
     */
    fun archiveAll(sessions: List<SessionSummary>): Int {
        val open = openSessionIds(Agent.CLAUDE.id)
        return sessions.filterNot { it.id in open }
            .count { saveTitle(it.folder, it.id, it.customTitle.orEmpty(), archived = true) }
    }

    /** The ids of the sessions open in a tab (a new chat has none until the CLI starts). */
    fun openSessionIds(agentId: String? = null): Set<String> =
        chats.filter { agentId == null || it.agent.id == agentId }.mapNotNull { it.session.sessionId }.toSet()

    /** Appends [title] to [sessionId]'s transcript; false (logged) when it can't be written. */
    private fun saveTitle(cwd: String, sessionId: String, title: String, archived: Boolean): Boolean = try {
        store.saveTitle(cwd, sessionId, title, archived)
        true
    } catch (e: IOException) {
        LOG.warn("Couldn't save the name of session $sessionId in its transcript", e)
        false
    }

    private fun defaultMode(): PermissionMode? = PermissionMode.fromCli(TetherSettings.getInstance().state.defaultMode)

    /**
     * The real claude process for [launch]. Returns at once; the shell environment (which can take seconds to load
     * right after the IDE starts), the binary lookup and the spawn happen on the process's own launch thread.
     */
    private fun defaultConnect(launch: SessionLaunch): CliConnection {
        val settings = TetherSettings.getInstance().state
        val claudePath = settings.claudePath.orEmpty()
        val extraArgs = ParametersListUtil.parse(settings.extraArgs.orEmpty())
        val tickets = settings.tickets
        return ClaudeProcess(File(launch.cwd)) {
            val env = EnvironmentUtil.getEnvironmentMap()
            val binary = ClaudeBinary.find(claudePath, env) ?: throw ClaudeNotFoundException()
            Launch(ClaudeCommand.build(binary, launch, extraArgs, tickets), env)
        }
    }

    /** Resolves the shell environment and executable on the process's launch thread, not the EDT. */
    private fun defaultAcpConnect(command: List<String>, cwd: String): CliConnection =
        ClaudeProcess(File(cwd), stripped = emptyList()) {
            val env = EnvironmentUtil.getEnvironmentMap()
            val name = command.first()
            val executable = if ('/' in name) name else PathEnvironmentVariableUtil.findInPath(name, env["PATH"], FileFilter { it.canExecute() })?.path
                ?: throw IllegalStateException("`$name` was not found on PATH. Set the ACP agent command, with the full path if needed, in Settings > Tools > Tether.")
            Launch(listOf(executable) + command.drop(1), env)
        }

    override fun dispose() {
        modelCatalog.clear()
        closeAll()
    }

    companion object {
        private val LOG = logger<Chats>()
        /** How long a [ModelProbe] may take to answer before it is stopped. */
        private const val PROBE_TIMEOUT_SECONDS = 30L
        fun getInstance(project: Project): Chats = project.service()
    }
}
