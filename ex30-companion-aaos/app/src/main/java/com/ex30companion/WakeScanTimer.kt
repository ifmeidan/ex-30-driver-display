package com.ex30companion

/** One scan opportunity per awake interval. All callbacks run on the bridge's main thread. */
internal class WakeScanTimer(
    private val schedule: (Runnable, Long) -> Unit,
    private val remove: (Runnable) -> Unit,
    private val onDue: () -> Unit,
) {
    var awake = false
        private set
    private var pending: Runnable? = null

    fun setAwake(active: Boolean) {
        if (awake == active) return
        awake = active
        if (!active) {
            pending?.let(remove)
            pending = null
            return
        }
        val task = object : Runnable {
            override fun run() {
                if (pending !== this) return
                pending = null
                onDue()
            }
        }
        pending = task
        schedule(task, 30_000L)
    }
}
