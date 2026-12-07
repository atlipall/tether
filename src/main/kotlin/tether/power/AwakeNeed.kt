package tether.power

/**
 * Why one chat might want the computer kept awake.
 *
 * @property working its agent is running a turn or background agents, and is not waiting for the user.
 * @property remoteControl Remote Control is on, so the chat can be continued from claude.ai or the Claude app.
 */
data class AwakeNeed(val working: Boolean, val remoteControl: Boolean) {
    companion object {
        val NONE = AwakeNeed(working = false, remoteControl = false)
    }
}

/** Which [AwakeNeed]s the user asked to keep the computer awake for, from the settings. */
data class AwakePolicy(val whileWorking: Boolean, val whileRemoteControl: Boolean) {
    /** Whether [needs], one per open chat, call for keeping the computer awake. */
    fun keepsAwake(needs: Collection<AwakeNeed>): Boolean =
        needs.any { whileWorking && it.working || whileRemoteControl && it.remoteControl }
}
