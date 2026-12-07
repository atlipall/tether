package tether.power

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.SystemInfo
import com.sun.jna.platform.win32.Kernel32
import java.io.IOException

/**
 * Stops the computer from going to sleep on its own while it is held. The display can still turn off and the user can
 * still put the computer to sleep. Not thread-safe, and may block: [SleepGuard] calls it from one thread of its own.
 */
internal interface SleepBlocker {
    /** Keeps the computer awake until [release]. Holding it again does nothing. */
    fun hold()

    /** Lets the computer sleep again. Does nothing when not held. */
    fun release()

    companion object {
        /** Why the computer stays awake, where the OS shows it (`systemd-inhibit --list`). */
        private const val REASON = "A Tether chat is working or has Remote Control on"

        /** The blocker for this OS; one that does nothing on an OS without a known way. */
        fun forThisOs(): SleepBlocker = when {
            SystemInfo.isMac -> ProcessBlocker { pid -> listOf("/usr/bin/caffeinate", "-i", "-w", pid) }
            SystemInfo.isLinux -> ProcessBlocker { pid ->
                listOf("systemd-inhibit", "--what=idle:sleep", "--mode=block", "--who=Tether", "--why=$REASON",
                    "tail", "--pid=$pid", "-f", "/dev/null")
            }
            SystemInfo.isWindows -> WindowsBlocker()
            else -> NoBlocker
        }
    }
}

/**
 * Holds by running a helper process that keeps the computer awake while it lives, and releases by stopping it. The
 * command is given the IDE's pid, so the helper ends by itself if the IDE dies without releasing.
 */
private class ProcessBlocker(private val command: (idePid: String) -> List<String>) : SleepBlocker {
    private var process: Process? = null

    override fun hold() {
        if (process?.isAlive == true) return
        val line = command(ProcessHandle.current().pid().toString())
        process = try {
            ProcessBuilder(line).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        } catch (e: IOException) {
            LOG.warn("Couldn't keep the computer awake with ${line.first()}", e)
            null
        }
    }

    override fun release() {
        process?.destroy()
        process = null
    }
}

/**
 * Holds through Windows' `SetThreadExecutionState`. The state belongs to the calling thread, so it must always be
 * called from the same one, as [SleepGuard] does; Windows drops it when the IDE exits.
 */
private class WindowsBlocker : SleepBlocker {
    private var held = false

    override fun hold() {
        if (held) return
        held = true
        setState(ES_CONTINUOUS or ES_SYSTEM_REQUIRED)
    }

    override fun release() {
        if (!held) return
        held = false
        setState(ES_CONTINUOUS)
    }

    private fun setState(flags: Int) {
        if (Kernel32.INSTANCE.SetThreadExecutionState(flags) == 0) LOG.warn("SetThreadExecutionState($flags) failed")
    }

    private companion object {
        const val ES_CONTINUOUS = 0x80000000.toInt()
        const val ES_SYSTEM_REQUIRED = 0x00000001
    }
}

private object NoBlocker : SleepBlocker {
    override fun hold() {}
    override fun release() {}
}

private val LOG = logger<SleepBlocker>()
