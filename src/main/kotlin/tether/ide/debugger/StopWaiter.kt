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
