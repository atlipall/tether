package tether.ide.debugger

import tether.cli.optionalString
import com.intellij.execution.RunManager
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.xdebugger.XDebugSession
import kotlinx.serialization.json.JsonObject
import tether.cli.McpTool
import tether.cli.ToolOutput
import tether.cli.long
import tether.ide.tools.Arg
import tether.ide.tools.ArgType
import tether.ide.tools.ChatIdeHost
import tether.ide.tools.Deadline
import tether.ide.tools.IdeTool
import tether.ide.tools.TOOL_TIMEOUT_MS
import tether.ide.tools.ToolUnavailable

private const val DEFAULT_WAIT_SECONDS = 30L
private const val MAX_WAIT_SECONDS = 300L

private val SESSION_ARG = Arg("session", ArgType.STRING, "The debug session's name as debug_status lists it; default the IDE's current session.", required = false)
private val THREAD_ARG = Arg("thread", ArgType.STRING, "The thread's name as the debugger shows it; default the thread that stopped.", required = false)
private val FRAME_ARG = Arg("frame", ArgType.INTEGER, "Frame index as stack_frames lists it; 0, the default, is the top frame.", required = false)
private val DEPTH_ARG = Arg("depth", ArgType.INTEGER, "Levels of nested values to show (default 1, at most $MAX_DEPTH).", required = false)
private val TIMEOUT_ARG = Arg("timeout_seconds", ArgType.INTEGER, "How long to wait for the program to stop (default $DEFAULT_WAIT_SECONDS, at most $MAX_WAIT_SECONDS).", required = false)

/** The debugger tools: reading and breakpoints are allowed without asking; running, stepping and evaluating ask. */
internal fun debuggerTools(host: ChatIdeHost): List<McpTool> = listOf(
    DebugStatusTool(host), ListBreakpointsTool(host), SetBreakpointTool(host), RemoveBreakpointTool(host),
    StackFramesTool(host), VariablesTool(host), DebugRunTool(host), EvaluateTool(host),
) + controlTools(host)

/** The tool that starts a run configuration under the debugger and waits for the program's first stop or end. */
private class DebugRunTool(host: ChatIdeHost) : IdeTool(host, listOf(
    Arg("configuration", ArgType.STRING, "The run configuration's name, as the IDE's run configuration list shows it."),
    TIMEOUT_ARG,
)) {
    override val name = "debug_run"
    override val description =
        "Starts one of the project's run configurations under the IDE's debugger and waits until the program stops " +
            "(at a breakpoint, for example) or ends, then says where it stopped. Set breakpoints first. The session " +
            "shows in the user's Debug tool window."

    override fun run(args: JsonObject): ToolOutput {
        val configuration = args.string("configuration")
        val runManager = RunManager.getInstance(host.project)
        val settings = runManager.findConfigurationByName(configuration) ?: throw ToolUnavailable(
            "No run configuration named '$configuration'. There are: ${runManager.allSettings.joinToString { "'${it.name}'" }.ifEmpty { "none" }}.")
        val sessions = DebugSessions(host)
        val waited = args.waitDeadline()
        val session = sessions.launch(settings, waited)
        sessions.markStartedByClaude(session)
        val outcome = StopWaiter.until(session.watched(), waited)
        return ToolOutput("Started '${session.sessionName}'.\n" + sessions.report(session, outcome, "paused", waited))
    }
}

private fun JsonObject.frameIndex(): Int = (long("frame") ?: 0L).toInt().also { if (it < 0) throw ToolUnavailable("Give frame as 0 or more.") }

private fun JsonObject.depth(): Int = (long("depth") ?: 1L).toInt().coerceIn(1, MAX_DEPTH)

/** The deadline for a control tool's wait, from `timeout_seconds`. */
private fun JsonObject.waitDeadline(): Deadline = Deadline((long("timeout_seconds") ?: DEFAULT_WAIT_SECONDS).coerceIn(1, MAX_WAIT_SECONDS) * 1000)

/** [url]'s file as [ChatIdeHost.display] shows it, or the URL's path when the file is gone. */
private fun ChatIdeHost.displayUrl(url: String): String =
    VirtualFileManager.getInstance().findFileByUrl(url)?.let(::display) ?: VfsUtilCore.urlToPath(url)

private class DebugStatusTool(host: ChatIdeHost) : IdeTool(host, emptyList()) {
    override val name = "debug_status"
    override val readOnly = true
    override val description =
        "The IDE's debug sessions (the user's and those you started), each running, paused (and where) or ended. Use it " +
            "to find a session to work with, or to check on one a control tool left running."

    override fun run(args: JsonObject) = ToolOutput(DebugSessions(host).status())
}

private class ListBreakpointsTool(host: ChatIdeHost) : IdeTool(host, emptyList()) {
    override val name = "list_breakpoints"
    override val readOnly = true
    override val description = "The line breakpoints set in the IDE, the user's and yours, with their conditions and log expressions."

    override fun run(args: JsonObject): ToolOutput {
        val all = Breakpoints.all(host.project)
        return ToolOutput(if (all.isEmpty()) "No breakpoints." else all.joinToString("\n") { Breakpoints.describe(it, host::displayUrl) })
    }
}

private class SetBreakpointTool(host: ChatIdeHost) : IdeTool(host, listOf(
    Arg("file_path", ArgType.STRING, "The file, absolute or relative to the working directory."),
    Arg("line", ArgType.INTEGER, "1-based line to stop at."),
    Arg("condition", ArgType.STRING, "Only stop when this expression, in the program's language, is true.", required = false),
    Arg("log_expression", ArgType.STRING, "Log this expression's value each time the line runs, without stopping.", required = false),
)) {
    override val name = "set_breakpoint"
    override val readOnly = true
    override val description =
        "Sets a line breakpoint in the IDE, as clicking the editor's gutter does, so a debug session stops there; the " +
            "user sees it in their editor. Setting one where a breakpoint already is replaces its condition and log " +
            "expression. Remove breakpoints you no longer need with remove_breakpoint."

    override fun run(args: JsonObject): ToolOutput {
        val breakpoint = Breakpoints.set(
            host.project, args.fileInCheckout(), args.int("line"),
            args.optionalString("condition"), args.optionalString("log_expression"), Deadline(TOOL_TIMEOUT_MS),
        )
        return ToolOutput("Breakpoint at ${Breakpoints.describe(breakpoint, host::displayUrl)}.")
    }
}

private class RemoveBreakpointTool(host: ChatIdeHost) : IdeTool(host, listOf(
    Arg("file_path", ArgType.STRING, "The file, absolute or relative to the working directory."),
    Arg("line", ArgType.INTEGER, "1-based line of the breakpoint."),
)) {
    override val name = "remove_breakpoint"
    override val readOnly = true
    override val description = "Removes the breakpoint on a line, yours or the user's."

    override fun run(args: JsonObject): ToolOutput {
        val file = args.file()
        val line = args.int("line")
        Breakpoints.remove(host.project, file, line, Deadline(TOOL_TIMEOUT_MS))
        return ToolOutput("Removed the breakpoint at ${host.display(file)}:$line.")
    }
}

private class StackFramesTool(host: ChatIdeHost) : IdeTool(host, listOf(SESSION_ARG, THREAD_ARG)) {
    override val name = "stack_frames"
    override val readOnly = true
    override val description =
        "The call stack of a paused debug session, top frame first, with each frame's file and line. Pass a frame's " +
            "index to variables or evaluate to look inside it."

    override fun run(args: JsonObject): ToolOutput {
        val sessions = DebugSessions(host)
        val session = sessions.paused(args.optionalString("session"))
        val frames = sessions.inThisPause(session) { stillPaused ->
            sessions.frames(session, args.optionalString("thread"), Deadline(TOOL_TIMEOUT_MS), stillPaused).map(sessions::frameLine)
        }
        return ToolOutput(DebugReport.frames(frames, cut = frames.size >= MAX_FRAMES))
    }
}

private class VariablesTool(host: ChatIdeHost) : IdeTool(host, listOf(
    SESSION_ARG, FRAME_ARG, DEPTH_ARG,
    Arg("path", ArgType.STRING, "A nested value to show instead of the whole frame: names joined by dots, such as user.address.", required = false),
)) {
    override val name = "variables"
    override val readOnly = true
    override val description =
        "The variables of a frame in a paused debug session, as the debugger's Variables view shows them: name, type " +
            "and value, with nested values opened to depth. Use path to look deeper into one value."

    override fun run(args: JsonObject): ToolOutput {
        val sessions = DebugSessions(host)
        val deadline = Deadline(TOOL_TIMEOUT_MS)
        val session = sessions.paused(args.optionalString("session"))
        val depth = args.depth()
        val path = args.optionalString("path")
        val text = sessions.inThisPause(session) { stillPaused ->
            val frame = sessions.frameAt(session, args.frameIndex(), deadline, stillPaused)
            val reader = ValueReader(deadline, stillValid = stillPaused)
            when (path) {
                null -> DebugReport.variables(reader.children(frame, depth - 1))
                else -> DebugReport.variable(reader.read(reader.find(frame, path), depth))
            }
        }
        return ToolOutput(text)
    }
}

/** What state a control tool needs its session in. */
private enum class Needs { PAUSED, RUNNING, ANY }

/**
 * A tool that makes the program move ([act], run on the EDT), then waits until it stops or ends and says where.
 * A pause that is not at a breakpoint is reported as [reason]. It asks for permission: the program runs. When the wait
 * runs out with the session still in the pause it started from, the debugger refused the command (the IDE drops a step
 * or resume it can't do without saying so), and the tool says so rather than that the program is still running.
 */
private class ControlTool(
    host: ChatIdeHost,
    override val name: String,
    override val description: String,
    private val needs: Needs,
    private val reason: String,
    private val act: (XDebugSession) -> Unit,
) : IdeTool(host, listOf(SESSION_ARG, TIMEOUT_ARG)) {
    override fun run(args: JsonObject): ToolOutput {
        val sessions = DebugSessions(host)
        val sessionName = args.optionalString("session")
        val session = when (needs) {
            Needs.PAUSED -> sessions.paused(sessionName)
            Needs.RUNNING -> sessions.running(sessionName)
            Needs.ANY -> sessions.find(sessionName)
        }
        val waited = args.waitDeadline()
        val pauseBefore = session.suspendContext
        val outcome = StopWaiter.after(session.watched(), waited) { waited.onEdt(host.project) { act(session) } }
        if (outcome == WaitOutcome.STILL_RUNNING && pauseBefore != null && session.isSuspended && session.suspendContext === pauseBefore) {
            throw ToolUnavailable("Session '${session.sessionName}' did not move; the debugger refused the command.")
        }
        return ToolOutput(sessions.report(session, outcome, reason, waited))
    }
}

private const val WAITS = "and waits until the program stops again (a breakpoint, an exception or a pause) or ends, then says where it stopped and shows that frame's variables"

/** The tools that resume, step, pause and stop a session. */
private fun controlTools(host: ChatIdeHost): List<McpTool> = listOf(
    ControlTool(host, "resume", "Resumes a paused debug session $WAITS.", Needs.PAUSED, "paused") { it.resume() },
    ControlTool(host, "step_over", "Runs the current line of a paused debug session, stepping over calls, $WAITS.", Needs.PAUSED, "step") { it.stepOver(false) },
    ControlTool(host, "step_into", "Steps into the call on the current line of a paused debug session $WAITS.", Needs.PAUSED, "step") { it.stepInto() },
    ControlTool(host, "step_out", "Runs a paused debug session until the current function returns $WAITS.", Needs.PAUSED, "step") { it.stepOut() },
    ControlTool(host, "pause", "Pauses a running debug session wherever it is and says where.", Needs.RUNNING, "paused") { it.pause() },
    ControlTool(host, "stop_debugging", "Stops a debug session and the program it runs.", Needs.ANY, "paused") { it.stop() },
)

private class EvaluateTool(host: ChatIdeHost) : IdeTool(host, listOf(
    Arg("expression", ArgType.STRING, "The expression, in the program's language."),
    SESSION_ARG, FRAME_ARG, DEPTH_ARG,
)) {
    override val name = "evaluate"
    override val description =
        "Evaluates an expression in a frame of a paused debug session, as the debugger's Evaluate dialog does, and shows " +
            "the result with nested values opened to depth. It can call functions and change the program's state."

    override fun run(args: JsonObject): ToolOutput {
        val sessions = DebugSessions(host)
        val deadline = Deadline(TOOL_TIMEOUT_MS)
        val expression = args.string("expression")
        val session = sessions.paused(args.optionalString("session"))
        val text = sessions.inThisPause(session) { stillPaused ->
            val frame = sessions.frameAt(session, args.frameIndex(), deadline, stillPaused)
            val value = sessions.evaluate(frame, expression, deadline)
            DebugReport.variable(ValueReader(deadline, stillValid = stillPaused).read(Entry(expression, value, value), args.depth()))
        }
        return ToolOutput(text)
    }
}
