# Debugger Tools Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Give Claude MCP tools to drive the IDE's debugger: breakpoints, starting a debug session, waiting for it to stop, stepping, and reading frames, variables and expressions.

**Architecture:** A new package `tether.ide.debugger` beside `tether.ide.tools`. Small units (`StopWaiter`, `ValueReader`, `DebugReport`, `Breakpoints`, `DebugSessions`) wrap the platform's XDebugger API. `DebuggerTools.kt` builds `IdeTool`s on top of them, and `ChatIdeHost.tools` lends them while the IDE tools setting is on. Control tools wait for the program to stop and say where it stopped (approach A in the spec).

**Tech Stack:** Kotlin 2.4, IntelliJ Platform 262 (WebStorm 2026.2.3), `com.intellij.xdebugger` API, JUnit 4 and `BasePlatformTestCase`.

**Spec:** `docs/superpowers/specs/2026-11-30-debugger-tools-design.md`

## Global Constraints

- The XDebugger and run-configuration APIs compile with the existing dependencies. A probe compiled on 2026-11-30 without changes to `build.gradle.kts` or `plugin.xml`, so don't add any.
- No inline comments (`//`, `/* */` in bodies). Document every class, function and property you add with KDoc (project `CLAUDE.md`).
- Work on branch `debugger-tools`. Never push `main`.
- Run Gradle with a JDK on `JAVA_HOME`: `export JAVA_HOME=$(find ~/.gradle/jdks -maxdepth 3 -name Home -type d | head -1)`. The build's own toolchain is WebStorm's JBR, as `gradle.properties` sets it.
- Run one test class with: `./gradlew test --tests 'tether.ide.debugger.<Class>'`
- Pure logic gets plain JUnit 4 tests (`@Test`, `org.junit.Assert`), as in `ProblemReportTest`. Anything that needs the IDE extends `BasePlatformTestCase` and calls tools on a pooled thread while dispatching EDT events, as `ScratchFileToolTest.create` does.
- Before each commit that changes `src/main`, run the `simplify` skill on the change.
- Use these error messages verbatim:
  - `No debug session. Start one with debug_run or ask the user to.`
  - `Session '<name>' is running; pause it or wait for a breakpoint.`
- Limits:
  - `variables` depth: default 1, max 3 (`MAX_DEPTH`)
  - 50 children per node (`MAX_CHILDREN`)
  - 500 characters per value (`MAX_VALUE_CHARS`)
  - 20,000 characters per answer (`MAX_OUTPUT_CHARS`)
  - `timeout_seconds`: default 30, max 300
  - each value read waits at most 5 s
  - 50 stack frames (`MAX_FRAMES`)
- Tools allowed without asking (`readOnly = true`): `debug_status`, `list_breakpoints`, `set_breakpoint`, `remove_breakpoint`, `stack_frames`, `variables`. All others ask.

## Where this plan differs from the spec

- **Stop reasons:** `XDebugSessionListener.sessionPaused()` doesn't say why the program paused. Stops are reported as `breakpoint` (an enabled line breakpoint at the paused position), `step` (after a step), or `paused` (anything else, including exceptions and `debugger;` statements). Task 8 updates the spec to match.
- **Base class:** the control tools extend `IdeTool`, not `WriteTool`. `WriteTool` re-checks changed files for errors, which doesn't apply to the debugger.
- **Self-referencing values:** these terminate because of the depth cap (at most 3 levels). Debugger values have no stable identity to track, so there's no "already shown" set.

## Files

| File | Responsibility |
|---|---|
| `src/main/kotlin/tether/ide/debugger/StopWaiter.kt` | `WaitOutcome`, `WatchedSession` (+ adapter for `XDebugSession`), `StopWaiter` |
| `src/main/kotlin/tether/ide/debugger/ValueReader.kt` | `Var`, `Listing`, `Entry`, `ValueReader` (callback tree → data, caps, path lookup) |
| `src/main/kotlin/tether/ide/debugger/DebugReport.kt` | `Stop`, `FrameLine`, `DebugReport` (all text formatting and output caps) |
| `src/main/kotlin/tether/ide/debugger/Breakpoints.kt` | `Breakpoints` (set/remove/list/describe line breakpoints) |
| `src/main/kotlin/tether/ide/debugger/DebugSessions.kt` | `DebugSessions` (finding sessions, frames, evaluate, launch, stop reports) |
| `src/main/kotlin/tether/ide/debugger/DebuggerTools.kt` | The MCP tools and `debuggerTools(host)` |
| `src/main/kotlin/tether/ide/tools/IdeTools.kt` (modify `tools` getter) | Lend the debugger tools |
| `src/test/kotlin/tether/ide/debugger/StopWaiterTest.kt` | JUnit 4 |
| `src/test/kotlin/tether/ide/debugger/ValueReaderTest.kt` | JUnit 4 with fake `XValue`/`XStackFrame` |
| `src/test/kotlin/tether/ide/debugger/DebugReportTest.kt` | JUnit 4 |
| `src/test/kotlin/tether/ide/debugger/BreakpointsTest.kt` | `BasePlatformTestCase`, real breakpoint manager, JavaScript file |
| `src/test/kotlin/tether/ide/debugger/DebuggerToolsTest.kt` | `BasePlatformTestCase`, tools without a session |

---

### Task 1: StopWaiter

**Files:**
- Create: `src/main/kotlin/tether/ide/debugger/StopWaiter.kt`
- Test: `src/test/kotlin/tether/ide/debugger/StopWaiterTest.kt`

**Interfaces:**
- Consumes: `tether.ide.tools.Deadline` (`remainingMs()`, `seconds`)
- Produces:
  - `internal enum class WaitOutcome { PAUSED, ENDED, STILL_RUNNING }`
  - `internal interface WatchedSession { val isSuspended: Boolean; val isStopped: Boolean; fun watch(onPause: () -> Unit, onStop: () -> Unit): AutoCloseable }`
  - `internal fun XDebugSession.watched(): WatchedSession`
  - `internal object StopWaiter { fun after(session: WatchedSession, deadline: Deadline, action: () -> Unit): WaitOutcome; fun until(session: WatchedSession, deadline: Deadline): WaitOutcome }`

- [ ] **Step 1: Write the failing test**

```kotlin
package tether.ide.debugger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tether.ide.tools.Deadline

class StopWaiterTest {
    private class FakeSession(override var isSuspended: Boolean = false, override var isStopped: Boolean = false) : WatchedSession {
        var pause: () -> Unit = {}
        var stop: () -> Unit = {}
        var closed = false

        override fun watch(onPause: () -> Unit, onStop: () -> Unit): AutoCloseable {
            pause = onPause
            stop = onStop
            return AutoCloseable { closed = true }
        }

        fun pauseAfter(ms: Long) = Thread { Thread.sleep(ms); pause() }.start()
    }

    @Test fun aPauseDuringTheActionIsNotMissed() {
        val session = FakeSession()
        assertEquals(WaitOutcome.PAUSED, StopWaiter.after(session, Deadline(1_000)) { session.pause() })
    }

    @Test fun waitsForAPauseThatComesLater() {
        val session = FakeSession()
        assertEquals(WaitOutcome.PAUSED, StopWaiter.after(session, Deadline(5_000)) { session.pauseAfter(100) })
    }

    @Test fun reportsTheEnd() {
        val session = FakeSession()
        assertEquals(WaitOutcome.ENDED, StopWaiter.after(session, Deadline(1_000)) { session.stop() })
    }

    @Test fun reportsStillRunningWhenTheDeadlinePasses() {
        assertEquals(WaitOutcome.STILL_RUNNING, StopWaiter.after(FakeSession(), Deadline(100)) {})
    }

    @Test fun untilReturnsAtOnceWhenAlreadyPaused() {
        assertEquals(WaitOutcome.PAUSED, StopWaiter.until(FakeSession(isSuspended = true), Deadline(0)))
    }

    @Test fun untilReportsAnEndedSession() {
        assertEquals(WaitOutcome.ENDED, StopWaiter.until(FakeSession(isStopped = true), Deadline(0)))
    }

    @Test fun untilWaitsForTheFirstPause() {
        val session = FakeSession()
        session.pauseAfter(100)
        assertEquals(WaitOutcome.PAUSED, StopWaiter.until(session, Deadline(5_000)))
    }

    @Test fun stopsWatchingAfterwards() {
        val session = FakeSession()
        StopWaiter.after(session, Deadline(1_000)) { session.pause() }
        assertTrue(session.closed)
    }
}
```

- [ ] **Step 2: Run the test and confirm it fails**

Run: `./gradlew test --tests 'tether.ide.debugger.StopWaiterTest'`
Expected: compilation fails with `Unresolved reference 'WatchedSession'`.

- [ ] **Step 3: Implement**

```kotlin
package tether.ide.debugger

import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebugSessionListener
import tether.ide.tools.Deadline
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** How a wait on a debug session ended. */
internal enum class WaitOutcome { PAUSED, ENDED, STILL_RUNNING }

/** The part of a debug session [StopWaiter] needs: [XDebugSession.watched] adapts the real one, tests fake it. */
internal interface WatchedSession {
    val isSuspended: Boolean
    val isStopped: Boolean

    /** Calls [onPause] when the session pauses and [onStop] when it ends, on any thread, until the handle is closed. */
    fun watch(onPause: () -> Unit, onStop: () -> Unit): AutoCloseable
}

/** This session as [StopWaiter] watches it, through an [XDebugSessionListener]. */
internal fun XDebugSession.watched(): WatchedSession = object : WatchedSession {
    override val isSuspended get() = this@watched.isSuspended
    override val isStopped get() = this@watched.isStopped

    override fun watch(onPause: () -> Unit, onStop: () -> Unit): AutoCloseable {
        val listener = object : XDebugSessionListener {
            override fun sessionPaused() = onPause()
            override fun sessionStopped() = onStop()
        }
        addSessionListener(listener)
        return AutoCloseable { removeSessionListener(listener) }
    }
}

/**
 * Waits for a debug session to pause or end, until a [Deadline]. It starts watching before anything that could make
 * the session stop, so a stop that comes at once is not missed. Blocks the calling thread: call it off the EDT.
 */
internal object StopWaiter {
    /** Runs [action] (a resume or a step) and waits for the session's next pause or its end. */
    fun after(session: WatchedSession, deadline: Deadline, action: () -> Unit): WaitOutcome {
        val outcome = CompletableFuture<WaitOutcome>()
        session.watch({ outcome.complete(WaitOutcome.PAUSED) }, { outcome.complete(WaitOutcome.ENDED) }).use {
            action()
            return outcome.within(deadline)
        }
    }

    /** Waits until the session is paused or has ended; answers at once when it already is. */
    fun until(session: WatchedSession, deadline: Deadline): WaitOutcome {
        val outcome = CompletableFuture<WaitOutcome>()
        session.watch({ outcome.complete(WaitOutcome.PAUSED) }, { outcome.complete(WaitOutcome.ENDED) }).use {
            if (session.isStopped) return WaitOutcome.ENDED
            if (session.isSuspended) return WaitOutcome.PAUSED
            return outcome.within(deadline)
        }
    }

    private fun CompletableFuture<WaitOutcome>.within(deadline: Deadline): WaitOutcome =
        try {
            get(deadline.remainingMs(), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            WaitOutcome.STILL_RUNNING
        }
}
```

- [ ] **Step 4: Run the test and confirm it passes**

Run: `./gradlew test --tests 'tether.ide.debugger.StopWaiterTest'`
Expected: 8 tests pass.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/tether/ide/debugger/StopWaiter.kt src/test/kotlin/tether/ide/debugger/StopWaiterTest.kt
git commit -m "Wait for a debug session to pause or end"
```

---

### Task 2: ValueReader

**Files:**
- Create: `src/main/kotlin/tether/ide/debugger/ValueReader.kt`
- Test: `src/test/kotlin/tether/ide/debugger/ValueReaderTest.kt`

**Interfaces:**
- Consumes: `Deadline`, `ToolUnavailable` from `tether.ide.tools`
- Produces:
  - `internal const val MAX_DEPTH = 3`, `MAX_CHILDREN = 50`, `NO_ANSWER = "(the debugger did not answer)"`
  - `internal data class Var(val name: String, val type: String?, val value: String, val hasChildren: Boolean, val children: Listing? = null)`
  - `internal data class Listing(val vars: List<Var>, val more: Int = 0, val error: String? = null)`
  - `internal class Entry(val name: String, val container: XValueContainer, val value: XValue?)`
  - `internal class ValueReader(deadline: Deadline, perValueMs: Long = 5_000)` with:
    - `fun children(container: XValueContainer, depth: Int): Listing`
    - `fun read(entry: Entry, depth: Int): Var`
    - `fun find(container: XValueContainer, path: String): Entry`
  - `depth` counts the levels opened below what is read: 0 opens nothing.

- [ ] **Step 1: Write the failing test**

```kotlin
package tether.ide.debugger

import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueGroup
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import tether.ide.tools.Deadline
import tether.ide.tools.ToolUnavailable

class ValueReaderTest {
    private class FakeValue(
        private val type: String?,
        private val text: String,
        private val answers: Boolean = true,
        private val kids: () -> List<Pair<String, XValue>> = { emptyList() },
    ) : XValue() {
        override fun computePresentation(node: XValueNode, place: XValuePlace) {
            if (answers) node.setPresentation(null, type, text, kids().isNotEmpty())
        }

        override fun computeChildren(node: XCompositeNode) = node.addChildren(childList(kids()), true)
    }

    private class FakeFrame(private val list: () -> XValueChildrenList) : XStackFrame() {
        override fun computeChildren(node: XCompositeNode) = node.addChildren(list(), true)
    }

    private companion object {
        fun childList(kids: List<Pair<String, XValue>>) = XValueChildrenList().apply { kids.forEach { (name, value) -> add(name, value) } }
        fun frameOf(vararg kids: Pair<String, XValue>) = FakeFrame { childList(kids.toList()) }
    }

    private val user = FakeValue("Object", "{…}") { listOf("name" to FakeValue("string", "\"Ann\"")) }
    private val frame = frameOf("n" to FakeValue("number", "3"), "user" to user)

    private fun reader(perValueMs: Long = 1_000) = ValueReader(Deadline(5_000), perValueMs)

    @Test fun readsTheFramesVariablesWithoutOpeningThem() = assertEquals(
        Listing(listOf(Var("n", "number", "3", false), Var("user", "Object", "{…}", true))),
        reader().children(frame, 0))

    @Test fun opensChildrenToTheGivenDepth() = assertEquals(
        Listing(listOf(Var("name", "string", "\"Ann\"", false))),
        reader().children(frame, 1).vars[1].children)

    @Test fun aSelfReferencingValueStopsAtTheDepth() {
        lateinit var node: FakeValue
        node = FakeValue("Node", "{…}") { listOf("next" to node) }
        var levels = 0
        var current: Var? = reader().read(Entry("head", node, node), MAX_DEPTH)
        while (current?.children != null) {
            levels++
            current = current.children!!.vars.single()
        }
        assertEquals(MAX_DEPTH, levels)
    }

    @Test fun keepsAtMostMaxChildrenAndCountsTheRest() {
        val many = frameOf(*Array(MAX_CHILDREN + 10) { "v$it" to FakeValue("number", "$it") })
        val listing = reader().children(many, 0)
        assertEquals(MAX_CHILDREN, listing.vars.size)
        assertEquals(10, listing.more)
    }

    @Test fun aValueThatNeverAnswersIsMarkedWithoutHanging() {
        val started = System.nanoTime()
        val listing = reader(perValueMs = 100).children(frameOf("slow" to FakeValue("x", "x", answers = false)), 0)
        assertEquals(NO_ANSWER, listing.vars.single().value)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
    }

    @Test fun groupsAreListedByNameBeforeValues() {
        val closure = object : XValueGroup("Closure") {
            override fun computeChildren(node: XCompositeNode) = node.addChildren(childList(listOf("y" to FakeValue("number", "2"))), true)
        }
        val withGroup = FakeFrame { childList(listOf("n" to FakeValue("number", "3"))).apply { addTopGroup(closure) } }
        assertEquals(
            listOf(Var("Closure", null, "", true, Listing(listOf(Var("y", "number", "2", false)))), Var("n", "number", "3", false)),
            reader().children(withGroup, 1).vars)
    }

    @Test fun findsANestedValueByPath() = assertEquals("name", reader().find(frame, "user.name").name)

    @Test fun aMissingPathPartIsNamed() {
        try {
            reader().find(frame, "user.age")
            fail("expected ToolUnavailable")
        } catch (e: ToolUnavailable) {
            assertEquals("No `age` in user.", e.message)
        }
    }
}
```

- [ ] **Step 2: Run the test and confirm it fails**

Run: `./gradlew test --tests 'tether.ide.debugger.ValueReaderTest'`
Expected: compilation fails with `Unresolved reference 'ValueReader'`.

- [ ] **Step 3: Implement**

```kotlin
package tether.ide.debugger

import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.ui.SimpleTextAttributes
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XDebuggerTreeNodeHyperlink
import com.intellij.xdebugger.frame.XFullValueEvaluator
import com.intellij.xdebugger.frame.XValue
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueContainer
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import com.intellij.xdebugger.frame.presentation.XValuePresentation
import tether.ide.tools.Deadline
import tether.ide.tools.ToolUnavailable
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.Icon

/** The most levels of nested values a tool opens. */
internal const val MAX_DEPTH = 3

/** The most children read from one frame, value or group. */
internal const val MAX_CHILDREN = 50

/** Shown in place of a value or listing the debugger did not produce in time. */
internal const val NO_ANSWER = "(the debugger did not answer)"

private const val PER_VALUE_MS = 5_000L

/** A value as the debugger's Variables view shows it; [children] is null when it was not opened. */
internal data class Var(val name: String, val type: String?, val value: String, val hasChildren: Boolean, val children: Listing? = null)

/** The children of a frame, value or group that were read, how many were left out, and the debugger's error, if any. */
internal data class Listing(val vars: List<Var>, val more: Int = 0, val error: String? = null)

/** A child before it is read; a group such as "Closure" has no [value]. */
internal class Entry(val name: String, val container: XValueContainer, val value: XValue?)

private class Entries(val entries: List<Entry>, val more: Int, val error: String?)

private class Shown(val type: String?, val value: String, val hasChildren: Boolean)

/**
 * Reads frames' and values' trees from the debugger, which answers through callbacks on its own threads. Each answer
 * is waited for at most [perValueMs], and never past [deadline], so one slow value can't use up a call; a value with no
 * answer reads as [NO_ANSWER]. Blocks the calling thread: call it off the EDT.
 */
internal class ValueReader(private val deadline: Deadline, private val perValueMs: Long = PER_VALUE_MS) {
    /** [container]'s children, each opened [depth] more levels (0: none opened). */
    fun children(container: XValueContainer, depth: Int): Listing {
        val listed = entries(container)
        return Listing(listed.entries.map { read(it, depth) }, listed.more, listed.error)
    }

    /** [entry]'s type and value, with its children opened [depth] levels (0: not opened). */
    fun read(entry: Entry, depth: Int): Var {
        val shown = entry.value?.let(::present) ?: Shown(null, "", hasChildren = true)
        val opened = if (depth > 0 && shown.hasChildren) children(entry.container, depth - 1) else null
        return Var(entry.name, shown.type, shown.value, shown.hasChildren, opened)
    }

    /**
     * The child [path] names below [container]: names joined by dots, such as `user.address`.
     *
     * @throws ToolUnavailable naming the first part that isn't there.
     */
    fun find(container: XValueContainer, path: String): Entry {
        var within = container
        var found: Entry? = null
        for (part in path.split('.')) {
            found = entries(within).entries.firstOrNull { it.name == part }
                ?: throw ToolUnavailable("No `$part` in ${found?.name ?: "the frame"}.")
            within = found.container
        }
        return found ?: throw ToolUnavailable("Give a path such as user.address.")
    }

    private fun entries(container: XValueContainer): Entries {
        val found = Collections.synchronizedList(mutableListOf<Entry>())
        val more = AtomicInteger()
        val done = CompletableFuture<String>()
        container.computeChildren(object : XCompositeNode {
            override fun addChildren(children: XValueChildrenList, last: Boolean) {
                children.topGroups.forEach { found += Entry(it.name, it, null) }
                for (i in 0 until children.size()) found += Entry(children.getName(i), children.getValue(i), children.getValue(i))
                children.bottomGroups.forEach { found += Entry(it.name, it, null) }
                if (last) done.complete("")
            }

            override fun tooManyChildren(remaining: Int) {
                more.set(remaining)
                done.complete("")
            }

            override fun setAlreadySorted(alreadySorted: Boolean) = Unit

            override fun setErrorMessage(errorMessage: String) {
                done.complete(errorMessage)
            }

            override fun setErrorMessage(errorMessage: String, link: XDebuggerTreeNodeHyperlink?) {
                done.complete(errorMessage)
            }

            override fun setMessage(message: String, icon: Icon?, attributes: SimpleTextAttributes, link: XDebuggerTreeNodeHyperlink?) = Unit
        })
        val error = answer(done, NO_ANSWER).ifEmpty { null }
        val listed = synchronized(found) { found.toList() }
        return Entries(listed.take(MAX_CHILDREN), more.get() + (listed.size - MAX_CHILDREN).coerceAtLeast(0), error)
    }

    private fun present(value: XValue): Shown {
        val shown = CompletableFuture<Shown>()
        value.computePresentation(object : XValueNode {
            override fun setPresentation(icon: Icon?, type: String?, value: String, hasChildren: Boolean) {
                shown.complete(Shown(type, value, hasChildren))
            }

            override fun setPresentation(icon: Icon?, presentation: XValuePresentation, hasChildren: Boolean) {
                shown.complete(Shown(presentation.type, render(presentation), hasChildren))
            }

            override fun setFullValueEvaluator(fullValueEvaluator: XFullValueEvaluator) = Unit
        }, XValuePlace.TREE)
        return answer(shown, Shown(null, NO_ANSWER, hasChildren = false))
    }

    private fun render(presentation: XValuePresentation): String = buildString {
        presentation.renderValue(object : XValuePresentation.XValueTextRenderer {
            override fun renderValue(value: String) { append(value) }
            override fun renderStringValue(value: String) { append('"').append(value).append('"') }
            override fun renderNumericValue(value: String) { append(value) }
            override fun renderKeywordValue(value: String) { append(value) }
            override fun renderValue(value: String, key: TextAttributesKey) { append(value) }
            override fun renderStringValue(value: String, additionalSpecialCharsToHighlight: String?, maxLength: Int) { append('"').append(value).append('"') }
            override fun renderComment(comment: String) { append(' ').append(comment) }
            override fun renderSpecialSymbol(symbol: String) { append(symbol) }
            override fun renderError(error: String) { append(error) }
        })
    }

    /** [future]'s value, or [otherwise] when it has none within [perValueMs] or by the deadline. */
    private fun <T> answer(future: CompletableFuture<T>, otherwise: T): T =
        try {
            future.get(minOf(perValueMs, deadline.remainingMs()), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            otherwise
        }
}
```

- [ ] **Step 4: Run the test and confirm it passes**

Run: `./gradlew test --tests 'tether.ide.debugger.ValueReaderTest'`
Expected: 8 tests pass. If a fake's constructor fails because the platform isn't initialised (`XValue`'s static setup needs the application), change the class to extend `BasePlatformTestCase`, rename the methods to `testXxx`, and drop `@Test`. Don't change the assertions.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/tether/ide/debugger/ValueReader.kt src/test/kotlin/tether/ide/debugger/ValueReaderTest.kt
git commit -m "Read debugger values into plain data with depth and size caps"
```

---

### Task 3: DebugReport

**Files:**
- Create: `src/main/kotlin/tether/ide/debugger/DebugReport.kt`
- Test: `src/test/kotlin/tether/ide/debugger/DebugReportTest.kt`

**Interfaces:**
- Consumes: `Var`, `Listing` (Task 2)
- Produces:
  - `internal const val MAX_FRAMES = 50`, `MAX_VALUE_CHARS = 500`, `MAX_OUTPUT_CHARS = 20_000`
  - `internal sealed interface Stop { data class Paused(val where: String, val reason: String); data class Ended(val exitCode: Int?); data class StillRunning(val seconds: Long) }`
  - `internal data class FrameLine(val text: String, val location: String?)`
  - `internal object DebugReport` with:
    - `fun variables(listing: Listing, maxChars: Int = MAX_OUTPUT_CHARS): String`
    - `fun variable(v: Var, maxChars: Int = MAX_OUTPUT_CHARS): String`
    - `fun frames(frames: List<FrameLine>, cut: Boolean): String`
    - `fun stop(session: String, stop: Stop, variables: String?): String`

- [ ] **Step 1: Write the failing test**

```kotlin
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
```

- [ ] **Step 2: Run the test and confirm it fails**

Run: `./gradlew test --tests 'tether.ide.debugger.DebugReportTest'`
Expected: compilation fails with `Unresolved reference 'DebugReport'`.

- [ ] **Step 3: Implement**

```kotlin
package tether.ide.debugger

/** The most stack frames a tool lists. */
internal const val MAX_FRAMES = 50

/** The most characters of one value shown. */
internal const val MAX_VALUE_CHARS = 500

/** The most characters of one answer. */
internal const val MAX_OUTPUT_CHARS = 20_000

private const val INDENT = "  "

/** How a debug session a control tool waited on ended up. */
internal sealed interface Stop {
    /** Paused at [where] (`file:line in function`) because of [reason]: `breakpoint`, `step` or `paused`. */
    data class Paused(val where: String, val reason: String) : Stop

    /** The program ended; [exitCode] when the process reported one. */
    data class Ended(val exitCode: Int?) : Stop

    /** Still running when the wait of [seconds] ran out. */
    data class StillRunning(val seconds: Long) : Stop
}

/** One stack frame as the debugger names it, and its `file:line` when it has one. */
internal data class FrameLine(val text: String, val location: String?)

/** The debugger tools' answers as short text for Claude, cut to [MAX_OUTPUT_CHARS]. */
internal object DebugReport {
    /** [listing] as one `name: type = value` line per variable, children indented below their parent. */
    fun variables(listing: Listing, maxChars: Int = MAX_OUTPUT_CHARS): String {
        val lines = mutableListOf<String>()
        addListing(lines, listing, 0)
        return if (lines.isEmpty()) "(no variables)" else fit(lines, maxChars)
    }

    /** [v] and its opened children, as [variables] shows them. */
    fun variable(v: Var, maxChars: Int = MAX_OUTPUT_CHARS): String {
        val lines = mutableListOf<String>()
        addVar(lines, v, 0)
        return fit(lines, maxChars)
    }

    /** One `#index text (file:line)` line per frame; [cut] adds a note that only the top [MAX_FRAMES] are listed. */
    fun frames(frames: List<FrameLine>, cut: Boolean): String {
        if (frames.isEmpty()) return "(no frames)"
        val lines = frames.mapIndexed { i, frame -> "#$i ${frame.text}" + (frame.location?.let { " ($it)" } ?: "") }
        return (if (cut) lines + "(only the top $MAX_FRAMES frames)" else lines).joinToString("\n")
    }

    /** What happened to [session], with the top frame's [variables] indented below a pause. */
    fun stop(session: String, stop: Stop, variables: String?): String = when (stop) {
        is Stop.Paused -> "Paused at ${stop.where} — ${stop.reason} (session '$session')" + (variables?.let { "\n" + it.prependIndent(INDENT) } ?: "")
        is Stop.Ended -> "Session '$session' ended" + (stop.exitCode?.let { " (exit code $it)" } ?: "") + "."
        is Stop.StillRunning ->
            "Session '$session' is still running after ${stop.seconds} s. Call debug_status to check on it, or pause to stop it where it is."
    }

    private fun addVar(lines: MutableList<String>, v: Var, level: Int) {
        lines += INDENT.repeat(level) + buildString {
            append(v.name)
            v.type?.let { append(": ").append(it) }
            if (v.value.isNotEmpty()) append(" = ").append(v.value.take(MAX_VALUE_CHARS)).append(if (v.value.length > MAX_VALUE_CHARS) "…" else "")
        }
        v.children?.let { addListing(lines, it, level + 1) }
    }

    private fun addListing(lines: MutableList<String>, listing: Listing, level: Int) {
        listing.vars.forEach { addVar(lines, it, level) }
        if (listing.more > 0) lines += INDENT.repeat(level) + "… ${listing.more} more"
        listing.error?.let { lines += INDENT.repeat(level) + "(error: $it)" }
    }

    private fun fit(lines: List<String>, maxChars: Int): String {
        val out = StringBuilder()
        for ((i, line) in lines.withIndex()) {
            if (out.length + line.length + 1 > maxChars) {
                return out.append("(cut: ${lines.size - i} more lines; ask for a narrower path or less depth)").toString()
            }
            out.append(line).append('\n')
        }
        return out.toString().trimEnd('\n')
    }
}
```

- [ ] **Step 4: Run the test and confirm it passes**

Run: `./gradlew test --tests 'tether.ide.debugger.DebugReportTest'`
Expected: 9 tests pass.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/tether/ide/debugger/DebugReport.kt src/test/kotlin/tether/ide/debugger/DebugReportTest.kt
git commit -m "Format the debugger tools' answers"
```

---

### Task 4: Breakpoints

**Files:**
- Create: `src/main/kotlin/tether/ide/debugger/Breakpoints.kt`
- Test: `src/test/kotlin/tether/ide/debugger/BreakpointsTest.kt`

**Interfaces:**
- Consumes: `Deadline.read(what, block)`, `Deadline.onEdt(project, block)`, `ToolUnavailable`
- Produces: `internal object Breakpoints` with:
  - `fun set(project: Project, file: VirtualFile, line: Int, condition: String?, logExpression: String?, deadline: Deadline): XLineBreakpoint<*>` (`line` is 1-based)
  - `fun remove(project: Project, file: VirtualFile, line: Int, deadline: Deadline)`
  - `fun all(project: Project): List<XLineBreakpoint<*>>`
  - `fun isAt(project: Project, position: XSourcePosition?): Boolean`
  - `fun describe(breakpoint: XLineBreakpoint<*>, display: (String) -> String): String` (`display` turns a file URL into the path to show)

- [ ] **Step 1: Write the failing test**

```kotlin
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
```

- [ ] **Step 2: Run the test and confirm it fails**

Run: `./gradlew test --tests 'tether.ide.debugger.BreakpointsTest'`
Expected: compilation fails with `Unresolved reference 'Breakpoints'`.

- [ ] **Step 3: Implement**

```kotlin
package tether.ide.debugger

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.WriteAction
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
            WriteAction.compute<XLineBreakpoint<*>, RuntimeException> {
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
            WriteAction.run<RuntimeException> { here.forEach(XDebuggerManager.getInstance(project).breakpointManager::removeBreakpoint) }
        }
    }

    /** Every line breakpoint in the project, the user's and Claude's. */
    fun all(project: Project): List<XLineBreakpoint<*>> = ReadAction.compute<List<XLineBreakpoint<*>>, RuntimeException> {
        XDebuggerManager.getInstance(project).breakpointManager.allBreakpoints.filterIsInstance<XLineBreakpoint<*>>()
    }

    /** Whether an enabled line breakpoint sits at [position]. */
    fun isAt(project: Project, position: XSourcePosition?): Boolean =
        position != null && all(project).any { it.isEnabled && it.fileUrl == position.file.url && it.line == position.line }

    /** [breakpoint] as `path:line`, then `(disabled)`, `if <condition>` and `logs <expression>` where they apply. */
    fun describe(breakpoint: XLineBreakpoint<*>, display: (String) -> String): String = buildString {
        append(display(breakpoint.fileUrl)).append(':').append(breakpoint.line + 1)
        if (!breakpoint.isEnabled) append(" (disabled)")
        breakpoint.conditionExpression?.expression?.takeIf { it.isNotBlank() }?.let { append(" if ").append(it) }
        breakpoint.logExpressionObject?.expression?.takeIf { it.isNotBlank() }?.let { append(" logs ").append(it) }
    }

    private fun <P : XBreakpointProperties<*>> placeAt(manager: XBreakpointManager, type: XLineBreakpointType<P>, file: VirtualFile, line: Int): XLineBreakpoint<P> =
        manager.findBreakpointAtLine(type, file, line) ?: manager.addLineBreakpoint(type, file.url, line, type.createBreakpointProperties(file, line))
}
```

- [ ] **Step 4: Run the test and confirm it passes**

Run: `./gradlew test --tests 'tether.ide.debugger.BreakpointsTest'`
Expected: 6 tests pass. Two things might need a fix:

- If `placeAt(…, type, …)` doesn't compile because Kotlin can't capture `XLineBreakpointType<*>`, cast once at the call: `@Suppress("UNCHECKED_CAST") (type as XLineBreakpointType<XBreakpointProperties<*>>)`.
- If `testRefusesALineNoBreakpointFits` fails because the JavaScript breakpoint type accepts blank line 4, change the test's line to one the type rejects (try line 3, `}`) and note in the commit message which lines it rejects.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/tether/ide/debugger/Breakpoints.kt src/test/kotlin/tether/ide/debugger/BreakpointsTest.kt
git commit -m "Set, remove and list line breakpoints through the IDE"
```

---

### Task 5: DebugSessions, the read tools and lending them

**Files:**
- Create: `src/main/kotlin/tether/ide/debugger/DebugSessions.kt`
- Create: `src/main/kotlin/tether/ide/debugger/DebuggerTools.kt`
- Modify: `src/main/kotlin/tether/ide/tools/IdeTools.kt` (the `tools` getter in `ChatIdeHost`, around line 31)
- Test: `src/test/kotlin/tether/ide/debugger/DebuggerToolsTest.kt`

**Interfaces:**
- Consumes:
  - from Task 1: `WaitOutcome`
  - from Task 2: `ValueReader`, `Entry`
  - from Task 3: `DebugReport`, `Stop`, `FrameLine`, `MAX_FRAMES`
  - from Task 4: `Breakpoints`
  - from `tether.ide.tools`: `ChatIdeHost` (`project`, `display(VirtualFile)`), `IdeTool`, `Arg`, `ArgType`, `Deadline`, `TOOL_TIMEOUT_MS`, `ToolUnavailable`
- Produces:
  - `internal class DebugSessions(host: ChatIdeHost)` with:
    - `find(name: String?): XDebugSession`, `paused(name: String?)`, `running(name: String?)`
    - `status(): String`
    - `frames(session, thread: String?, deadline): List<XStackFrame>`, `frameAt(session, index: Int, deadline): XStackFrame`, `frameLine(frame): FrameLine`
    - `evaluate(frame, expression: String, deadline): XValue`
    - `report(session, outcome: WaitOutcome, reason: String, waited: Deadline): String`
    - `markStartedByClaude(session)`
  - `internal fun debuggerTools(host: ChatIdeHost): List<McpTool>`
  - private arg helpers in `DebuggerTools.kt`: `SESSION_ARG`, `FRAME_ARG`, `DEPTH_ARG`, `TIMEOUT_ARG`, `JsonObject.frameIndex()`, `JsonObject.depth()`, `JsonObject.waitDeadline()`

- [ ] **Step 1: Write the failing test**

```kotlin
package tether.ide.debugger

import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import tether.cli.ToolOutput
import tether.ide.tools.ChatIdeHost
import java.util.concurrent.Callable

/** The debugger tools in a test IDE, which has no debug sessions or run configurations. */
class DebuggerToolsTest : BasePlatformTestCase() {
    private fun host() = project.basePath!!.let { dir -> ChatIdeHost(project, dir) { dir } }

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

    fun testTheDebuggerToolsAreLentWithTheOtherIdeTools() {
        assertTrue(host().tools.map { it.name }.containsAll(listOf("debug_status", "set_breakpoint", "variables")))
    }
}
```

- [ ] **Step 2: Run the test and confirm it fails**

Run: `./gradlew test --tests 'tether.ide.debugger.DebuggerToolsTest'`
Expected: compilation fails with `Unresolved reference 'debuggerTools'`.

- [ ] **Step 3: Implement `DebugSessions.kt`**

```kotlin
package tether.ide.debugger

import com.intellij.openapi.util.Key
import com.intellij.ui.SimpleColoredText
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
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
     * The paused [session]'s frames on [thread] (the thread that stopped when null), top first, at most [MAX_FRAMES].
     *
     * @throws ToolUnavailable when the session isn't paused, the thread isn't there, or the debugger fails or is too slow.
     */
    fun frames(session: XDebugSession, thread: String?, deadline: Deadline): List<XStackFrame> {
        val stack = stack(session, thread)
        val top = stack.topFrame ?: return emptyList()
        val below = Collections.synchronizedList(mutableListOf<XStackFrame>())
        val done = CompletableFuture<Unit>()
        stack.computeStackFrames(1, object : XExecutionStack.XStackFrameContainer {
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

    /** Frame [index] (0 = top) of the thread that stopped. @throws ToolUnavailable when there is no such frame. */
    fun frameAt(session: XDebugSession, index: Int, deadline: Deadline): XStackFrame =
        frames(session, null, deadline).getOrNull(index) ?: throw ToolUnavailable("No frame $index; stack_frames lists them.")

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
     * reported as `breakpoint`, any other as [reason]; a pause lists the top frame's variables. [waited] is the wait's
     * deadline; the variables get a fresh [TOOL_TIMEOUT_MS].
     */
    fun report(session: XDebugSession, outcome: WaitOutcome, reason: String, waited: Deadline): String {
        val stop = when (outcome) {
            WaitOutcome.PAUSED -> Stop.Paused(pausedAt(session), if (Breakpoints.isAt(host.project, session.currentPosition)) "breakpoint" else reason)
            WaitOutcome.ENDED -> Stop.Ended(session.debugProcess.processHandler.exitCode)
            WaitOutcome.STILL_RUNNING -> Stop.StillRunning(waited.seconds)
        }
        val variables = if (outcome == WaitOutcome.PAUSED) session.currentStackFrame?.let { topFrame ->
            DebugReport.variables(ValueReader(Deadline(TOOL_TIMEOUT_MS)).children(topFrame, 0))
        } else null
        return DebugReport.stop(session.sessionName, stop, variables)
    }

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
```

- [ ] **Step 4: Implement `DebuggerTools.kt` with the read tools**

```kotlin
package tether.ide.debugger

import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFileManager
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
    StackFramesTool(host), VariablesTool(host),
)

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
        val frames = sessions.frames(session, args.optionalString("thread"), Deadline(TOOL_TIMEOUT_MS))
        return ToolOutput(DebugReport.frames(frames.map(sessions::frameLine), cut = frames.size >= MAX_FRAMES))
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
        val frame = sessions.frameAt(sessions.paused(args.optionalString("session")), args.frameIndex(), deadline)
        val reader = ValueReader(deadline)
        val depth = args.depth()
        val text = when (val path = args.optionalString("path")) {
            null -> DebugReport.variables(reader.children(frame, depth - 1))
            else -> DebugReport.variable(reader.read(reader.find(frame, path), depth))
        }
        return ToolOutput(text)
    }
}
```

- [ ] **Step 5: Lend the tools in `IdeTools.kt`**

Add `import tether.ide.debugger.debuggerTools`, and change the `tools` getter in `ChatIdeHost` from

```kotlin
        (if (settings.ideTools) readTools(this) + writeTools(this) else emptyList()) + BugReportTool(this)
```

to

```kotlin
        (if (settings.ideTools) readTools(this) + writeTools(this) + debuggerTools(this) else emptyList()) + BugReportTool(this)
```

- [ ] **Step 6: Run the tests and confirm they pass**

Run: `./gradlew test --tests 'tether.ide.debugger.*' --tests 'tether.ide.tools.BugReportToolTest'`
Expected: every test passes. `BugReportToolTest.testTheToolIsLentEvenWithIdeToolsOff` still sees only `bug_report`.

- [ ] **Step 7: Commit**

```bash
git add src/main/kotlin/tether/ide/debugger/DebugSessions.kt src/main/kotlin/tether/ide/debugger/DebuggerTools.kt src/main/kotlin/tether/ide/tools/IdeTools.kt src/test/kotlin/tether/ide/debugger/DebuggerToolsTest.kt
git commit -m "Let Claude read debug sessions and set breakpoints"
```

---

### Task 6: Control tools and evaluate

**Files:**
- Modify: `src/main/kotlin/tether/ide/debugger/DebuggerTools.kt`
- Test: `src/test/kotlin/tether/ide/debugger/DebuggerToolsTest.kt`

**Interfaces:**
- Consumes:
  - from Task 1: `StopWaiter.after`, `XDebugSession.watched()`
  - from Task 5: `DebugSessions.paused/running/find/report/frameAt/evaluate`, `SESSION_ARG`, `TIMEOUT_ARG`, `FRAME_ARG`, `DEPTH_ARG`, `waitDeadline()`, `frameIndex()`, `depth()`
  - from Task 2: `ValueReader`, `Entry`
- Produces: the tools `resume`, `step_over`, `step_into`, `step_out`, `pause`, `stop_debugging` and `evaluate`, none of them `readOnly`.

- [ ] **Step 1: Add the failing test to `DebuggerToolsTest`**

```kotlin
    fun testControlToolsAndEvaluateNeedASession() {
        for (name in listOf("resume", "step_over", "step_into", "step_out", "pause", "stop_debugging")) assertNeedsASession(name)
        assertNeedsASession("evaluate", buildJsonObject { put("expression", JsonPrimitive("1 + 1")) })
    }
```

Add the imports `kotlinx.serialization.json.JsonPrimitive` and `kotlinx.serialization.json.put`.

- [ ] **Step 2: Run the test and confirm it fails**

Run: `./gradlew test --tests 'tether.ide.debugger.DebuggerToolsTest'`
Expected: `testControlToolsAndEvaluateNeedASession` fails with `NoSuchElementException` (`single` finds no `resume` tool).

- [ ] **Step 3: Implement — append to `DebuggerTools.kt`**

```kotlin
/** What state a control tool needs its session in. */
private enum class Needs { PAUSED, RUNNING, ANY }

/**
 * A tool that makes the program move ([act], run on the EDT), then waits until it stops or ends and says where.
 * A pause that is not at a breakpoint is reported as [reason]. It asks for permission: the program runs.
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
        val outcome = StopWaiter.after(session.watched(), waited) { waited.onEdt(host.project) { act(session) } }
        return ToolOutput(sessions.report(session, outcome, reason, waited))
    }
}

private const val WAITS = "and waits until the program stops again (a breakpoint, an exception or a pause) or ends, then says where it stopped and shows that frame's variables"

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
        val frame = sessions.frameAt(sessions.paused(args.optionalString("session")), args.frameIndex(), deadline)
        val value = sessions.evaluate(frame, expression, deadline)
        return ToolOutput(DebugReport.variable(ValueReader(deadline).read(Entry(expression, value, value), args.depth())))
    }
}
```

Add `import com.intellij.xdebugger.XDebugSession` and change `debuggerTools` to:

```kotlin
internal fun debuggerTools(host: ChatIdeHost): List<McpTool> = listOf(
    DebugStatusTool(host), ListBreakpointsTool(host), SetBreakpointTool(host), RemoveBreakpointTool(host),
    StackFramesTool(host), VariablesTool(host), EvaluateTool(host),
) + controlTools(host)
```

- [ ] **Step 4: Run the tests and confirm they pass**

Run: `./gradlew test --tests 'tether.ide.debugger.DebuggerToolsTest'`
Expected: 5 tests pass.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/tether/ide/debugger/DebuggerTools.kt src/test/kotlin/tether/ide/debugger/DebuggerToolsTest.kt
git commit -m "Let Claude resume, step, pause and stop a debug session and evaluate in it"
```

---

### Task 7: debug_run

**Files:**
- Modify: `src/main/kotlin/tether/ide/debugger/DebugSessions.kt` (add `launch`)
- Modify: `src/main/kotlin/tether/ide/debugger/DebuggerTools.kt` (add `DebugRunTool`)
- Test: `src/test/kotlin/tether/ide/debugger/DebuggerToolsTest.kt`

**Interfaces:**
- Consumes: `StopWaiter.until`, `XDebugSession.watched()`, `DebugSessions.report/markStartedByClaude`, `TIMEOUT_ARG`, `waitDeadline()`
- Produces:
  - `DebugSessions.launch(settings: RunnerAndConfigurationSettings, deadline: Deadline): XDebugSession`
  - the tool `debug_run` (not `readOnly`)

- [ ] **Step 1: Add the failing tests to `DebuggerToolsTest`**

```kotlin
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
```

- [ ] **Step 2: Run the tests and confirm they fail**

Run: `./gradlew test --tests 'tether.ide.debugger.DebuggerToolsTest'`
Expected: both new tests fail. The first throws `NoSuchElementException` because there's no `debug_run` tool; the second fails because the set lacks `debug_run`.

- [ ] **Step 3: Add `launch` to `DebugSessions`**

```kotlin
    /**
     * Starts [settings] under the debugger, as the IDE's Debug button does, and answers its new session. The listener
     * is attached before the start, so the session is not missed however fast it comes.
     *
     * @throws ToolUnavailable when no session for it starts by [deadline] (it can't be debugged, or a build before it is slow).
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
            return deadline.await(started, "Starting '${settings.name}' under the debugger")
        } finally {
            connection.disconnect()
        }
    }
```

Add the imports `com.intellij.execution.ProgramRunnerUtil`, `com.intellij.execution.RunnerAndConfigurationSettings`, `com.intellij.execution.executors.DefaultDebugExecutor`, `com.intellij.xdebugger.XDebugProcess` and `com.intellij.xdebugger.XDebuggerManagerListener`.

- [ ] **Step 4: Add `DebugRunTool` to `DebuggerTools.kt` and lend it**

```kotlin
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
```

Add `import com.intellij.execution.RunManager`. Then add `DebugRunTool(host)` to the list in `debuggerTools`, after `VariablesTool(host)`.

- [ ] **Step 5: Run every debugger test and confirm they pass**

Run: `./gradlew test --tests 'tether.ide.debugger.*'`
Expected: every test in `StopWaiterTest`, `ValueReaderTest`, `DebugReportTest`, `BreakpointsTest` and `DebuggerToolsTest` passes.

- [ ] **Step 6: Run the whole suite**

Run: `./gradlew test`
Expected: the full suite passes, as it did on `main`.

- [ ] **Step 7: Commit**

```bash
git add src/main/kotlin/tether/ide/debugger/DebugSessions.kt src/main/kotlin/tether/ide/debugger/DebuggerTools.kt src/test/kotlin/tether/ide/debugger/DebuggerToolsTest.kt
git commit -m "Let Claude start a run configuration under the debugger"
```

---

### Task 8: Check it by hand in a running IDE, and bring the spec up to date

The automated tests can't run a real debug session: the test IDE has no Node or debugger connection. This task checks the parts only a live session exercises.

**Files:**
- Modify: `docs/superpowers/specs/2026-11-30-debugger-tools-design.md`
- Modify: whichever `src/main` file a check below shows is wrong

- [ ] **Step 1: Start the sandbox IDE**

Run: `./gradlew runIde`. Open a scratch folder containing `server.js`:

```js
function handle(req) {
  const count = req.items.length;
  const user = { name: req.name, address: { city: "Reykjavík" } };
  return `${user.name}: ${count}`;
}

for (let i = 0; i < 3; i++) {
  console.log(handle({ name: "Ann", items: new Array(i) }));
}
setTimeout(() => {}, 120_000);
```

Add a Node.js run configuration named `server` for it.

- [ ] **Step 2: Drive it from a Tether chat**

Ask Claude in the Tether chat to do each of these, and check each answer:

1. `set_breakpoint` on `server.js` line 4 with condition `count > 1`, then `list_breakpoints`.
   - **Expect:** `server.js:4 if count > 1`, and the red dot is in the gutter.
2. `debug_run` `server`.
   - **Expect:** `Paused at server.js:4 in handle — breakpoint`, followed by `count = 2`, `req` and `user`.
3. `variables` with `path` `user.address`.
   - **Expect:** `city: string = "Reykjavík"`, or the type text the JS debugger uses.
4. `stack_frames`.
   - **Expect:** `#0 handle (server.js:4)` and a frame for the loop.
5. `evaluate` `user.name.toUpperCase()`.
   - **Expect:** `"ANN"`.
6. `step_over`.
   - **Expect:** `— step` at line 5 or back in the loop.
7. `resume` with `timeout_seconds` 90.
   - **Expect:** it comes back after 90 s with `still running` (the `setTimeout` keeps Node alive). Claude Code must not time the call out.
8. `pause`, then `stop_debugging`.
   - **Expect:** `Paused at …`, then `Session 'server' ended`.
9. `debug_status` while the user has a second debug session open.
   - **Expect:** both are listed, and only Claude's says `started by Claude`.

- [ ] **Step 3: Check the IDE log**

Open **Help → Show Log in Finder**, and in `idea.log` look for exceptions from `tether.ide.debugger` or thread assertions such as `Access is allowed from event dispatch thread only`. If `computeChildren` or `computePresentation` assert the EDT, call them inside `Deadline.onEdt` in `ValueReader.entries` and `ValueReader.present`. The waits stay off the EDT.

- [ ] **Step 4: Fix what failed**

Each fix gets a test where one is possible, and its own commit.

- If values show a placeholder such as `Collecting data…`, change `present` to take the last presentation given within the per-value wait, instead of the first.
- If step 7 timed out in Claude Code before 90 s, lower `MAX_WAIT_SECONDS` to just under that limit, and update the spec and the `TIMEOUT_ARG` description.

- [ ] **Step 5: Bring the spec up to date**

In `docs/superpowers/specs/2026-11-30-debugger-tools-design.md`:

- Replace `` `Stopped(position, reason)` (breakpoint, step or exception) `` with: `PAUSED` (reported as `breakpoint` at an enabled line breakpoint, `step` after a step, `paused` otherwise, including exceptions).
- Replace "built on `IdeTool` and `WriteTool`" with "built on `IdeTool`".
- Replace "doesn't open a value it has already shown, so self-referencing objects don't loop" with "stops at the depth cap, so self-referencing objects don't loop".
- Note any limit changed in step 4.

- [ ] **Step 6: Commit**

```bash
git add docs/superpowers/specs/2026-11-30-debugger-tools-design.md
git commit -m "Bring the debugger tools design up to date with the build"
```
