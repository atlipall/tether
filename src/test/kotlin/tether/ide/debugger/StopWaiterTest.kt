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
