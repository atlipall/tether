package tether.power

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import tether.settings.TetherSettings
import java.util.concurrent.Executors

/**
 * Keeps the computer from going to sleep while any open chat needs it, as the settings ask: while an agent works,
 * while Remote Control is on, or both. Chats report their [AwakeNeed] as it changes and are [forget]-ed when closed;
 * the settings page calls [refresh] after a change. Any thread, and quick: the [SleepBlocker] runs on [worker], which
 * must always be the same single thread (Windows ties the state to the thread that set it).
 */
@Service(Service.Level.APP)
class SleepGuard internal constructor(
    private val blocker: SleepBlocker,
    private val policy: () -> AwakePolicy,
    private val worker: (Runnable) -> Unit,
) : Disposable {
    constructor() : this(SleepBlocker.forThisOs(), ::policyFromSettings, oneThread())

    private val lock = Any()
    private val needs = HashMap<Any, AwakeNeed>()
    private var held = false

    /** [owner], a chat, now needs [need]. */
    fun update(owner: Any, need: AwakeNeed) = synchronized(lock) {
        if (need == AwakeNeed.NONE) needs.remove(owner) else needs[owner] = need
        apply()
    }

    /** [owner] closed and needs nothing any more. */
    fun forget(owner: Any) = update(owner, AwakeNeed.NONE)

    /** Applies the settings again, after the user changed them. */
    fun refresh() = synchronized(lock) { apply() }

    /** Lets the computer sleep again when the IDE closes. */
    override fun dispose() = synchronized(lock) {
        needs.clear()
        apply()
    }

    /** Holds or releases the blocker when whether the computer should stay awake changed. */
    private fun apply() {
        val wanted = policy().keepsAwake(needs.values)
        if (wanted == held) return
        held = wanted
        worker(if (wanted) Runnable(blocker::hold) else Runnable(blocker::release))
    }

    companion object {
        fun getInstance(): SleepGuard = service()

        private fun policyFromSettings(): AwakePolicy = TetherSettings.getInstance().state.let {
            AwakePolicy(whileWorking = it.keepAwakeWhileWorking, whileRemoteControl = it.keepAwakeWithRemoteControl)
        }

        /** A thread of Tether's own that runs tasks in order and lives as long as the IDE. */
        private fun oneThread(): (Runnable) -> Unit =
            Executors.newSingleThreadExecutor { Thread(it, "Tether sleep guard").apply { isDaemon = true } }::execute
    }
}
