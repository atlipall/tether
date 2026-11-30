# Debugger tools — design

## Goal

Let Claude use the IDE's debugger through Tether's in-process MCP server: set breakpoints, start or attach to a debug
session, wait for it to stop, step, and read stack frames, variables and expressions. The tools work with any debugger
built on the platform's XDebugger API (JavaScript/Node in WebStorm, Java/Kotlin, Python, Go…).

## Decisions

- **Sessions:** Claude can work with sessions the user started and can start its own from an existing run
  configuration.
- **Permissions:** reading (status, breakpoints, frames, variables) and setting or removing breakpoints are allowed
  without asking (`readOnly = true`). Launching, resuming, stepping, pausing, stopping and evaluating ask, since they run
  the program or can change its state.
- **Stepping** is in the first version.
- **Waiting (approach A):** every control tool (`debug_run`, `resume`, `step_*`) waits until the program stops, ends or
  a timeout passes, and returns where it stopped. A timeout is not an error: it reports that the program is still
  running, and `debug_status` or `pause` take over from there.

## Tools

| Tool | Asks? | What it does |
|---|---|---|
| `debug_status` | no | Debug sessions (the user's and Claude's), each running or paused, and where it's paused. |
| `list_breakpoints` | no | Line breakpoints with condition, log expression and enabled state. |
| `set_breakpoint` | no | `file_path`, `line`, optional `condition`, optional `log_expression` (a log breakpoint doesn't stop). |
| `remove_breakpoint` | no | `file_path`, `line`. |
| `stack_frames` | no | Frames of the paused thread; optional `session`, `thread`. |
| `variables` | no | A frame's variables; optional `frame` (index, default 0), `depth` (default 1, max 3), `path` (e.g. `user.address`). |
| `debug_run` | yes | Starts the run configuration `configuration` under the debugger and waits for the first stop. |
| `resume`, `step_over`, `step_into`, `step_out` | yes | Each waits for the next stop. Optional `timeout_seconds` (default 30, max 300). |
| `pause`, `stop_debugging` | yes | |
| `evaluate` | yes | `expression` in the selected frame (optional `frame`). |

Every tool that acts on a session takes an optional `session` name and defaults to the IDE's current one. When the user
has started sessions as well, results say which session they came from.

A stop is reported as one line followed by the top frame's variables, one per line:

```
Paused at src/server.js:42 in handle() — breakpoint (session "server")
  req = IncomingMessage {…}
  count = 3
```

## Structure

New package `tether.ide.debugger`:

- **`DebugSessions`** finds sessions through `XDebuggerManager`, by name or the current one. It turns "no session" and
  "not paused" into a `ToolUnavailable` with a clear message.
- **`StopWaiter`** registers an `XDebugSessionListener` *before* the control call (`resume()`, a step, or the launch),
  so a stop that happens before the wait begins is not missed. It then waits on a future until the session pauses or
  stops, or the deadline passes, and returns `PAUSED` (reported as `breakpoint` at an enabled line breakpoint, `step` after a step, `paused` otherwise, including exceptions),
  `Ended(exitCode)` or `StillRunning`. The listener is removed afterwards.
- **`ValueReader`** turns the callback-based tree (`XStackFrame.computeChildren`, `XValue.computePresentation`,
  `XCompositeNode`) into `Frame(file, line, method)` and `Var(name, type, value, children)`. It waits on each callback
  with the shared deadline, applies the limits below, and stops at the depth cap, so
  self-referencing objects don't loop.
- **`DebuggerTools.kt`** holds the tools, built on `IdeTool`. The ones that don't ask set
  `readOnly = true`. `ChatIdeHost.tools` adds `debuggerTools(this)` next to `readTools` and `writeTools`, under the same
  IDE tools setting.

### Threads and timing

- Tool calls arrive on a pooled thread.
- Calls that change a session or breakpoints (`resume`, steps, `XBreakpointManager.addLineBreakpoint`) run on the EDT,
  inside a write action where the API requires one.
- Reading values goes through the debugger's own threads; `ValueReader` only waits on futures and never blocks the EDT.
- `debug_run` finds the configuration with `RunManager`, starts it with `ProgramRunnerUtil.executeConfiguration` and
  the debug executor, takes the new session from `XDebuggerManager.TOPIC` (`processStarted`), and hands it to
  `StopWaiter`.

## Errors

Every failure is a `ToolUnavailable` the model can act on:

- No session: "No debug session. Start one with debug_run or ask the user to."
- Reading while running: "Session 'X' is running; pause it or wait for a breakpoint."
- `debug_run` with an unknown name lists the run configurations that exist.
- `set_breakpoint` on a line where no breakpoint type fits (`XLineBreakpointType.canPutAt`) says so.
- A frame that ends or resumes while it's being read reports that the program moved on instead of hanging.
- A control tool that times out is not an error: it reports that the program is still running.

## Limits

- `variables` depth: default 1, max 3.
- At most 50 children per node.
- Each value's text is cut at 500 characters.
- The whole output is capped at about 20 KB, and the result says what it left out.
- `timeout_seconds`: default 30, max 300.
- Each read of a value has its own short timeout, so one slow value can't use up the whole call's time.

## Testing

In the existing `BasePlatformTestCase` style, calling tools off the EDT as `IdeToolsTest.offEdt` does.

- **`StopWaiter`:** a fake `XDebugSession` that pauses, stops, never stops, or pauses before the wait begins.
- **`ValueReader`:** fake `XValue`/`XStackFrame` trees covering depth, the caps, a self-referencing value and a value
  that never answers.
- **Breakpoint tools:** the real `XBreakpointManager` on a JavaScript file (the test IDE is WebStorm).
- **A live session from start to finish:** not automated, since it would need Node and a debugger connection in the test
  IDE. Checked by hand with `runIde`: debug a small Node script, hit a breakpoint, step, and read variables.

## Out of scope for the first version

Exception breakpoints, method and field breakpoints, changing variable values, choosing a thread to step, attaching to
a process that wasn't started from a run configuration, and breakpoints outside the chat's checkout.
