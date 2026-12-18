package dev.freefall.android

import android.os.Handler
import android.os.Looper

/** The activity log and the running state, shared by the service and the screen. */
object AgentBus {
    private val main = Handler(Looper.getMainLooper())
    private val lines = ArrayDeque<String>()
    private val listeners = mutableSetOf<() -> Unit>()

    @Volatile var running = false
        private set

    fun setRunning(v: Boolean) {
        running = v
        notifyAll()
    }

    fun log(line: String) {
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > 300) lines.removeFirst()
        }
        notifyAll()
    }

    fun text(): String = synchronized(lines) { lines.joinToString("\n") }

    fun clear() {
        synchronized(lines) { lines.clear() }
        notifyAll()
    }

    fun listen(l: () -> Unit) { main.post { listeners += l } }
    fun unlisten(l: () -> Unit) { main.post { listeners -= l } }

    private fun notifyAll() = main.post { listeners.toList().forEach { it() } }
}
