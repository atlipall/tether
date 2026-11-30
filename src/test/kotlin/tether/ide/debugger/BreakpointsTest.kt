package tether.ide.debugger

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runWriteAction
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.SuspendPolicy
import tether.ide.tools.Deadline
import tether.ide.tools.ToolUnavailable
import java.util.concurrent.Callable

/** [Breakpoints] against the IDE's real breakpoint manager and WebStorm's JavaScript breakpoint type. */
class BreakpointsTest : BasePlatformTestCase() {
    override fun tearDown() {
        try {
            val manager = XDebuggerManager.getInstance(project).breakpointManager
            runWriteAction { Breakpoints.all(project).forEach(manager::removeBreakpoint) }
        } finally {
            super.tearDown()
        }
    }

    private fun <T> offEdt(block: () -> T): T {
        val future = ApplicationManager.getApplication().executeOnPooledThread(Callable { runCatching(block) })
        PlatformTestUtil.waitWithEventsDispatching("Breakpoints did not finish", { future.isDone }, 30)
        return future.get().getOrThrow()
    }

    private fun app() = myFixture.addFileToProject("app.js", "function f(x) {\n  return x + 1;\n}\n\nf(1);\n").virtualFile

    private fun listed() = Breakpoints.all(project).map { bp -> Breakpoints.describe(bp) { url -> url.substringAfterLast('/') } }

    fun testSetsAConditionalBreakpointAndListsIt() {
        val file = app()
        offEdt { Breakpoints.set(project, file, 2, "x > 1", null, Deadline(30_000)) }
        assertEquals(listOf("app.js:2 if x > 1"), listed())
    }

    fun testSettingTheSameLineAgainReplacesItsConditionAndLogExpression() {
        val file = app()
        offEdt { Breakpoints.set(project, file, 2, "x > 1", null, Deadline(30_000)) }
        val again = offEdt { Breakpoints.set(project, file, 2, null, "x", Deadline(30_000)) }
        assertEquals(listOf("app.js:2 logs x"), listed())
        assertEquals(SuspendPolicy.NONE, again.suspendPolicy)
    }

    fun testIsAtMatchesOnlyItsLine() {
        val file = app()
        val bp = offEdt { Breakpoints.set(project, file, 2, null, null, Deadline(30_000)) }
        assertTrue(Breakpoints.isAt(project, bp.sourcePosition))
        assertFalse(Breakpoints.isAt(project, null))
    }

    fun testALogBreakpointIsNotWhereThePauseIs() {
        val file = app()
        val bp = offEdt { Breakpoints.set(project, file, 2, null, "x", Deadline(30_000)) }
        assertFalse(Breakpoints.isAt(project, bp.sourcePosition))
    }

    fun testRemovesIt() {
        val file = app()
        offEdt { Breakpoints.set(project, file, 2, null, null, Deadline(30_000)) }
        offEdt { Breakpoints.remove(project, file, 2, Deadline(30_000)) }
        assertEquals(emptyList<String>(), listed())
    }

    fun testRefusesALineNoBreakpointFits() {
        val file = app()
        val error = runCatching { offEdt { Breakpoints.set(project, file, 4, null, null, Deadline(30_000)) } }.exceptionOrNull()
        assertTrue("$error", error is ToolUnavailable && error.message!!.startsWith("No breakpoint can go on line 4"))
    }

    fun testRemovingWhereThereIsNoneSaysSo() {
        val file = app()
        val error = runCatching { offEdt { Breakpoints.remove(project, file, 2, Deadline(30_000)) } }.exceptionOrNull()
        assertEquals("No breakpoint on line 2.", error?.message)
    }
}
