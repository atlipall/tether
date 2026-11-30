package tether.ide.debugger

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.breakpoints.SuspendPolicy
import com.intellij.xdebugger.breakpoints.XBreakpointManager
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import tether.ide.tools.Deadline
import tether.ide.tools.ToolUnavailable

/** Line breakpoints set, removed and listed through the IDE's breakpoint manager, so they show in the editor's gutter. */
internal object Breakpoints {
    /**
     * Sets a breakpoint on 1-based [line] of [file], or updates the one already there, with the breakpoint type of the
     * highest priority that fits the line. [condition] makes it stop only when true; [logExpression] makes it log the
     * value and not stop. Changes the manager on the EDT in a write action.
     *
     * @throws ToolUnavailable when no breakpoint type fits the line.
     */
    fun set(project: Project, file: VirtualFile, line: Int, condition: String?, logExpression: String?, deadline: Deadline): XLineBreakpoint<*> {
        val line0 = line - 1
        val type = deadline.read("Finding a breakpoint type") {
            XDebuggerUtil.getInstance().lineBreakpointTypes.filter { it.canPutAt(file, line0, project) }.maxByOrNull { it.priority }
        } ?: throw ToolUnavailable("No breakpoint can go on line $line (a blank line, a comment, or a file no debugger handles).")
        return deadline.onEdt(project) {
            runWriteAction<XLineBreakpoint<*>> {
                placeAt(XDebuggerManager.getInstance(project).breakpointManager, type, file, line0).apply {
                    isEnabled = true
                    setCondition(condition)
                    setLogExpression(logExpression)
                    suspendPolicy = if (logExpression == null) SuspendPolicy.ALL else SuspendPolicy.NONE
                }
            }
        }
    }

    /**
     * Removes every breakpoint on 1-based [line] of [file].
     *
     * @throws ToolUnavailable when there is none.
     */
    fun remove(project: Project, file: VirtualFile, line: Int, deadline: Deadline) {
        val here = all(project).filter { it.fileUrl == file.url && it.line == line - 1 }
        if (here.isEmpty()) throw ToolUnavailable("No breakpoint on line $line.")
        deadline.onEdt(project) {
            runWriteAction { here.forEach(XDebuggerManager.getInstance(project).breakpointManager::removeBreakpoint) }
        }
    }

    /** Every line breakpoint in the project, the user's and Claude's. */
    fun all(project: Project): List<XLineBreakpoint<*>> = runReadActionBlocking {
        XDebuggerManager.getInstance(project).breakpointManager.allBreakpoints.filterIsInstance<XLineBreakpoint<*>>()
    }

    /** Whether an enabled line breakpoint that stops the program (not one that only logs) sits at [position]. */
    fun isAt(project: Project, position: XSourcePosition?): Boolean =
        position != null && all(project).any {
            it.isEnabled && it.suspendPolicy != SuspendPolicy.NONE && it.fileUrl == position.file.url && it.line == position.line
        }

    /** [breakpoint] as `path:line`, then `(disabled)`, `if <condition>` and `logs <expression>` where they apply. */
    fun describe(breakpoint: XLineBreakpoint<*>, display: (String) -> String): String = buildString {
        append(display(breakpoint.fileUrl)).append(':').append(breakpoint.line + 1)
        if (!breakpoint.isEnabled) append(" (disabled)")
        breakpoint.conditionExpression?.expression?.takeIf { it.isNotBlank() }?.let { append(" if ").append(it) }
        breakpoint.logExpressionObject?.expression?.takeIf { it.isNotBlank() }?.let { append(" logs ").append(it) }
    }

    private fun <P : XBreakpointProperties<*>> placeAt(manager: XBreakpointManager, type: XLineBreakpointType<P>, file: VirtualFile, line: Int): XLineBreakpoint<P> =
        manager.findBreakpointsAtLine<XLineBreakpoint<P>, P>(type, file, line).firstOrNull() ?: manager.addLineBreakpoint(type, file.url, line, type.createBreakpointProperties(file, line))
}
