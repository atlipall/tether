package tether.ide.debugger

import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.openapi.util.Key
import com.intellij.ui.SimpleColoredText
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebuggerManagerListener
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import tether.ide.tools.ChatIdeHost
import tether.ide.tools.Deadline
import tether.ide.tools.TOOL_TIMEOUT_MS
import tether.ide.tools.ToolUnavailable
import java.util.Collections
import java.util.concurrent.CompletableFuture

private val STARTED_BY_CLAUDE = Key.create<Boolean>("tether.debugger.startedByClaude")

/**
 * The project's debug sessions as the debugger tools see them: found by name, checked for state, and described for
 * Claude with paths relative to [host]'s folder. The methods that read frames or values block: call them off the EDT.
 */
internal class DebugSessions(private val host: ChatIdeHost) {
    private val manager get() = XDebuggerManager.getInstance(host.project)

    /** Every debug session in the project, the user's and Claude's. */
    fun all(): List<XDebugSession> = manager.debugSessions.toList()

    /**
     * The session named [name], else the IDE's current one.
     *
     * @throws ToolUnavailable when there is none, or none by that name.
     */
    fun find(name: String?): XDebugSession {
        val sessions = all()
        if (sessions.isEmpty()) throw ToolUnavailable("No debug session. Start one with debug_run or ask the user to.")
        if (name == null) return manager.currentSession ?: sessions.first()
        return sessions.firstOrNull { it.sessionName == name }
            ?: throw ToolUnavailable("No debug session named '$name'. There are: ${sessions.joinToString { "'${it.sessionName}'" }}.")
    }

    /** As [find], and paused. */
    fun paused(name: String?): XDebugSession = find(name).also {
        if (!it.isSuspended) throw ToolUnavailable("Session '${it.sessionName}' is running; pause it or wait for a breakpoint.")
    }

    /** As [find], and running. */
    fun running(name: String?): XDebugSession = find(name).also {
        if (it.isSuspended) throw ToolUnavailable("Session '${it.sessionName}' is already paused.")
    }

    /** Remembers, on the session's process, that debug_run started [session]. */
    fun markStartedByClaude(session: XDebugSession) = session.debugProcess.processHandler.putUserData(STARTED_BY_CLAUDE, true)

    /**
     * Starts [settings] under the debugger, as the IDE's Debug button does, and answers its new session. The listener
     * is attached before the start, so the session is not missed however fast it comes.
     *
     * @throws ToolUnavailable when no session for it starts by [deadline] (it can't be debugged, or a build before it is
     *   slow), saying it may still be starting and to check with debug_status rather than start it again.
     */
    fun launch(settings: RunnerAndConfigurationSettings, deadline: Deadline): XDebugSession {
        val started = CompletableFuture<XDebugSession>()
        val connection = host.project.messageBus.connect()
        try {
            connection.subscribe(XDebuggerManager.TOPIC, object : XDebuggerManagerListener {
                override fun processStarted(debugProcess: XDebugProcess) {
                    if (debugProcess.session.runProfile?.name == settings.configuration.name) started.complete(debugProcess.session)
                }
            })
            val executor = DefaultDebugExecutor.getDebugExecutorInstance()
            deadline.onEdt(host.project) { ProgramRunnerUtil.executeConfiguration(settings, executor) }
            return try {
                deadline.await(started, "Starting '${settings.name}' under the debugger")
            } catch (_: ToolUnavailable) {
                throw ToolUnavailable(
                    "No debug session for '${settings.name}' started within ${deadline.seconds} s. It may still be starting " +
                        "(a build before it can be slow): call debug_status to check on it rather than debug_run again.")
            }
        } finally {
            connection.disconnect()
        }
    }

    /** One line per session: its name, whether it is current or Claude started it, and whether it runs, is paused (where) or ended. */
    fun status(): String {
        val sessions = all()
        if (sessions.isEmpty()) return "No debug sessions."
        val current = manager.currentSession
        return sessions.joinToString("\n") { session ->
            val tags = listOfNotNull("current".takeIf { session == current }, "started by Claude".takeIf { startedByClaude(session) })
            val state = when {
                session.isStopped -> "ended"
                session.isSuspended -> "paused at ${where(session.currentPosition)}"
                else -> "running"
            }
            "'${session.sessionName}'" + (if (tags.isEmpty()) "" else " (${tags.joinToString()})") + ": $state"
        }
    }

    /**
     * Runs [read] on [session] while it stays in the pause it is in now, handing [read] a check that is true while it
     * does (pass it on to [frames] and [ValueReader] so they stop early).
     *
     * @throws ToolUnavailable saying the session moved on when it resumed, paused somewhere else or ended before [read]
     *   finished, whether [read] answered or gave up.
     */
    fun <T> inThisPause(session: XDebugSession, read: (stillPaused: () -> Boolean) -> T): T {
        val pause = session.suspendContext
        val stillPaused = { pause != null && session.isSuspended && session.suspendContext === pause }
        val result = try {
            read(stillPaused)
        } catch (e: ToolUnavailable) {
            throw if (stillPaused()) e else movedOn(session)
        }
        if (!stillPaused()) throw movedOn(session)
        return result
    }

    /**
     * The paused [session]'s frames on [thread] (the thread that stopped when null), top first, at most [MAX_FRAMES].
     * Once enough are listed, or [stillValid] turns false, the debugger is told to stop listing.
     *
     * @throws ToolUnavailable when the session isn't paused, the thread isn't there, or the debugger fails or is too slow.
     */
    fun frames(session: XDebugSession, thread: String?, deadline: Deadline, stillValid: () -> Boolean = { true }): List<XStackFrame> {
        val stack = stack(session, thread)
        val top = stack.topFrame ?: return emptyList()
        val below = Collections.synchronizedList(mutableListOf<XStackFrame>())
        val done = CompletableFuture<Unit>()
        stack.computeStackFrames(1, object : XExecutionStack.XStackFrameContainer {
            override fun isObsolete() = done.isDone || !stillValid()

            override fun addStackFrames(stackFrames: List<XStackFrame>, last: Boolean) {
                below += stackFrames
                if (last || below.size >= MAX_FRAMES - 1) done.complete(Unit)
            }

            override fun errorOccurred(errorMessage: String) {
                done.completeExceptionally(IllegalStateException(errorMessage))
            }
        })
        deadline.await(done, "Listing the stack frames")
        return (listOf(top) + synchronized(below) { below.toList() }).take(MAX_FRAMES)
    }

    /** Frame [index] (0 = top) of the thread that stopped, listed as [frames] does. @throws ToolUnavailable when there is no such frame. */
    fun frameAt(session: XDebugSession, index: Int, deadline: Deadline, stillValid: () -> Boolean = { true }): XStackFrame =
        frames(session, null, deadline, stillValid).getOrNull(index) ?: throw ToolUnavailable("No frame $index; stack_frames lists them.")

    /** [frame] as the debugger names it, and where it is. */
    fun frameLine(frame: XStackFrame): FrameLine =
        FrameLine(SimpleColoredText().also(frame::customizeTextPresentation).toString(), frame.sourcePosition?.let(::where))

    /**
     * [expression] evaluated in [frame]; this can run code in the program.
     *
     * @throws ToolUnavailable when the debugger can't evaluate here, the expression fails, or it takes too long.
     */
    fun evaluate(frame: XStackFrame, expression: String, deadline: Deadline): XValue {
        val evaluator = frame.evaluator ?: throw ToolUnavailable("This debugger can't evaluate expressions in this frame.")
        val result = CompletableFuture<XValue>()
        evaluator.evaluate(expression, object : XDebuggerEvaluator.XEvaluationCallback {
            override fun evaluated(value: XValue) {
                result.complete(value)
            }

            override fun errorOccurred(errorMessage: String) {
                result.completeExceptionally(IllegalStateException(errorMessage))
            }
        }, frame.sourcePosition)
        return deadline.await(result, "Evaluating `$expression`")
    }

    /**
     * A control tool's answer once its wait on [session] ended with [outcome]. A pause at an enabled breakpoint is
     * reported as `breakpoint`, any other as [reason]; a pause lists the top frame's variables, or says the session
     * moved on before they were read. [waited] is the wait's deadline; the variables get a fresh [TOOL_TIMEOUT_MS].
     */
    fun report(session: XDebugSession, outcome: WaitOutcome, reason: String, waited: Deadline): String {
        val stop = when (outcome) {
            WaitOutcome.PAUSED -> Stop.Paused(pausedAt(session), if (Breakpoints.isAt(host.project, session.currentPosition)) "breakpoint" else reason)
            WaitOutcome.ENDED -> Stop.Ended(session.debugProcess.processHandler.exitCode)
            WaitOutcome.STILL_RUNNING -> Stop.StillRunning(waited.seconds)
        }
        val variables = if (outcome == WaitOutcome.PAUSED) topFrameVariables(session) else null
        return DebugReport.stop(session.sessionName, stop, variables)
    }

    /** The paused [session]'s top frame's variables, or why they could not be read; null when there is no frame. */
    private fun topFrameVariables(session: XDebugSession): String? =
        try {
            inThisPause(session) { stillPaused ->
                session.currentStackFrame?.let { topFrame ->
                    DebugReport.variables(ValueReader(Deadline(TOOL_TIMEOUT_MS), stillValid = stillPaused).children(topFrame, 0))
                }
            }
        } catch (e: ToolUnavailable) {
            e.message
        }

    private fun movedOn(session: XDebugSession) =
        ToolUnavailable("Session '${session.sessionName}' moved on (resumed or ended) while its values were being read.")

    private fun pausedAt(session: XDebugSession): String {
        val frame = session.currentStackFrame ?: return where(session.currentPosition)
        return "${where(session.currentPosition)} in ${frameLine(frame).text}"
    }

    private fun stack(session: XDebugSession, thread: String?): XExecutionStack {
        val context = session.suspendContext
            ?: throw ToolUnavailable("Session '${session.sessionName}' is running; pause it or wait for a breakpoint.")
        if (thread == null) {
            return context.activeExecutionStack ?: throw ToolUnavailable("No thread is paused in '${session.sessionName}'.")
        }
        val stacks = context.executionStacks
        return stacks.firstOrNull { it.displayName == thread }
            ?: throw ToolUnavailable("No thread '$thread'. Threads: ${stacks.joinToString { "'${it.displayName}'" }}.")
    }

    private fun startedByClaude(session: XDebugSession) = session.debugProcess.processHandler.getUserData(STARTED_BY_CLAUDE) == true

    private fun where(position: XSourcePosition?): String =
        position?.let { "${host.display(it.file)}:${it.line + 1}" } ?: "an unknown place"
}
