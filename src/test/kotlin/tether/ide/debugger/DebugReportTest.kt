package tether.ide.debugger

import org.junit.Assert.assertEquals
import org.junit.Test

class DebugReportTest {
    @Test fun variablesAreIndentedWithTypesAndWhatWasLeftOut() = assertEquals(
        """
        count: number = 3
        user: Object = {name: …}
          name: string = "Ann"
          … 2 more
        Closure
        """.trimIndent(),
        DebugReport.variables(Listing(listOf(
            Var("count", "number", "3", false),
            Var("user", "Object", "{name: …}", true, Listing(listOf(Var("name", "string", "\"Ann\"", false)), more = 2)),
            Var("Closure", null, "", true),
        ))))

    @Test fun anErrorIsShownWhereTheChildrenWouldBe() = assertEquals(
        "x: Object = {…}\n  (error: Cannot read)",
        DebugReport.variable(Var("x", "Object", "{…}", true, Listing(emptyList(), error = "Cannot read"))))

    @Test fun noVariablesSaysSo() = assertEquals("(no variables)", DebugReport.variables(Listing(emptyList())))

    @Test fun longValuesAreCut() = assertEquals(
        "s: string = ${"x".repeat(MAX_VALUE_CHARS)}…",
        DebugReport.variable(Var("s", "string", "x".repeat(MAX_VALUE_CHARS + 100), false)))

    @Test fun theAnswerIsCutAtTheLimitWithANote() = assertEquals(
        "v0: number = 0\nv1: number = 1\n(cut: 8 more lines; ask for a narrower path or less depth)",
        DebugReport.variables(Listing(List(10) { Var("v$it", "number", "$it", false) }), maxChars = 40))

    @Test fun framesAreNumberedWithTheirPlace() = assertEquals(
        "#0 handle (src/server.js:42)\n#1 <anonymous>\n(only the top $MAX_FRAMES frames)",
        DebugReport.frames(listOf(FrameLine("handle", "src/server.js:42"), FrameLine("<anonymous>", null)), cut = true))

    @Test fun aPauseSaysWhereWhyAndShowsTheVariables() = assertEquals(
        "Paused at src/server.js:42 in handle — breakpoint (session 'server')\n  req = 1",
        DebugReport.stop("server", Stop.Paused("src/server.js:42 in handle", "breakpoint"), "req = 1"))

    @Test fun anEndGivesTheExitCodeWhenKnown() {
        assertEquals("Session 'server' ended (exit code 0).", DebugReport.stop("server", Stop.Ended(0), null))
        assertEquals("Session 'server' ended.", DebugReport.stop("server", Stop.Ended(null), null))
    }

    @Test fun stillRunningSaysWhatToDoNext() = assertEquals(
        "Session 'server' is still running after 30 s. Call debug_status to check on it, or pause to stop it where it is.",
        DebugReport.stop("server", Stop.StillRunning(30), null))
}
