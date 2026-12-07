package tether.power

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepGuardTest {
    private var holds = 0
    private var policy = AwakePolicy(whileWorking = true, whileRemoteControl = false)

    private val blocker = object : SleepBlocker {
        var held = false
        override fun hold() { held = true; holds++ }
        override fun release() { held = false }
    }

    private val guard = SleepGuard(blocker, { policy }, Runnable::run)
    private val chatA = Any()
    private val chatB = Any()

    private val working = AwakeNeed(working = true, remoteControl = false)
    private val remote = AwakeNeed(working = false, remoteControl = true)

    @Test fun nothingIsHeldWhenBothSettingsAreOff() {
        policy = AwakePolicy(whileWorking = false, whileRemoteControl = false)
        guard.update(chatA, AwakeNeed(working = true, remoteControl = true))
        assertFalse(blocker.held)
    }

    @Test fun aWorkingChatKeepsTheComputerAwakeUntilItStops() {
        guard.update(chatA, working)
        assertTrue(blocker.held)
        guard.update(chatA, AwakeNeed.NONE)
        assertFalse(blocker.held)
    }

    @Test fun itStaysHeldWhileAnyChatStillWorks() {
        guard.update(chatA, working)
        guard.update(chatB, working)
        guard.update(chatA, AwakeNeed.NONE)
        assertTrue(blocker.held)
        guard.forget(chatB)
        assertFalse(blocker.held)
        assertEquals("held once, not again for the second chat", 1, holds)
    }

    @Test fun remoteControlCountsOnlyWhenItsSettingIsOn() {
        guard.update(chatA, remote)
        assertFalse(blocker.held)
        policy = policy.copy(whileRemoteControl = true)
        guard.refresh()
        assertTrue(blocker.held)
    }

    @Test fun remoteControlAloneKeepsItAwakeWhenWorkingIsOff() {
        policy = AwakePolicy(whileWorking = false, whileRemoteControl = true)
        guard.update(chatA, working)
        assertFalse(blocker.held)
        guard.update(chatA, AwakeNeed(working = true, remoteControl = true))
        assertTrue(blocker.held)
    }

    @Test fun aTurnEndingWithRemoteControlOnKeepsItHeldWithoutHoldingAgain() {
        policy = AwakePolicy(whileWorking = true, whileRemoteControl = true)
        guard.update(chatA, AwakeNeed(working = true, remoteControl = true))
        guard.update(chatA, remote)
        assertTrue(blocker.held)
        assertEquals(1, holds)
    }

    @Test fun turningTheSettingOffLetsTheComputerSleep() {
        guard.update(chatA, working)
        policy = policy.copy(whileWorking = false)
        guard.refresh()
        assertFalse(blocker.held)
    }

    @Test fun closingTheIdeLetsTheComputerSleep() {
        guard.update(chatA, working)
        guard.dispose()
        assertFalse(blocker.held)
    }
}
