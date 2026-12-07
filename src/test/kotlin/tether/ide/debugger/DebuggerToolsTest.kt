package tether.ide.debugger

import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import tether.cli.ToolOutput
import tether.ide.tools.ChatIdeHost
import java.util.concurrent.Callable

/** The debugger tools in a test IDE, which has no debug sessions or run configurations. */
class DebuggerToolsTest : BasePlatformTestCase() {
    private fun host() = project.basePath!!.let { dir -> ChatIdeHost(project, dir, cwd = { dir }) }

    private fun call(name: String, args: JsonObject = buildJsonObject {}): ToolOutput {
        val tool = debuggerTools(host()).single { it.name == name }
        val future = ApplicationManager.getApplication().executeOnPooledThread(Callable { tool.call(args) })
        PlatformTestUtil.waitWithEventsDispatching("The tool did not finish", { future.isDone }, 30)
        return future.get()
    }

    private fun assertNeedsASession(name: String, args: JsonObject = buildJsonObject {}) {
        val out = call(name, args)
        assertTrue(name, out.isError)
        assertEquals(name, "No debug session. Start one with debug_run or ask the user to.", out.text)
    }

    fun testStatusSaysThereAreNoSessions() = assertEquals("No debug sessions.", call("debug_status").text)

    fun testListBreakpointsSaysThereAreNone() = assertEquals("No breakpoints.", call("list_breakpoints").text)

    fun testFramesAndVariablesNeedASession() {
        assertNeedsASession("stack_frames")
        assertNeedsASession("variables")
    }

    fun testControlToolsAndEvaluateNeedASession() {
        for (name in listOf("resume", "step_over", "step_into", "step_out", "pause", "stop_debugging")) assertNeedsASession(name)
        assertNeedsASession("evaluate", buildJsonObject { put("expression", JsonPrimitive("1 + 1")) })
    }

    fun testTheDebuggerToolsAreLentWithTheOtherIdeTools() {
        assertTrue(host().tools.map { it.name }.containsAll(listOf("debug_status", "set_breakpoint", "variables")))
    }

    fun testDebugRunNamesTheConfigurationsThatExist() {
        val out = call("debug_run", buildJsonObject { put("configuration", JsonPrimitive("nope")) })
        assertTrue(out.isError)
        assertEquals("No run configuration named 'nope'. There are: none.", out.text)
    }

    fun testReadingAndBreakpointsAreAllowedAndTheRestAsk() {
        val tools = debuggerTools(host())
        assertEquals(
            setOf("debug_status", "list_breakpoints", "set_breakpoint", "remove_breakpoint", "stack_frames", "variables"),
            tools.filter { it.readOnly }.map { it.name }.toSet())
        assertEquals(
            setOf("debug_run", "resume", "step_over", "step_into", "step_out", "pause", "stop_debugging", "evaluate"),
            tools.filterNot { it.readOnly }.map { it.name }.toSet())
    }
}
