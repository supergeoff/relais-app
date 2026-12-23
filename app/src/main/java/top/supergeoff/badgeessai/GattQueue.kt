package top.supergeoff.badgeessai

import android.os.Handler

/** One GATT operation at a time, each with a time limit. All calls come on [handler]. */
class GattQueue(private val handler: Handler, private val onFailure: (status: Int) -> Unit) {
    private class Op(val start: () -> Boolean, val done: () -> Unit)

    private val waiting = ArrayDeque<Op>()
    private var current: Op? = null
    private val timeout = Runnable { fail(STATUS_TIMEOUT) }

    fun add(start: () -> Boolean, done: () -> Unit = {}) {
        waiting.addLast(Op(start, done))
        next()
    }

    /** To call from the GATT callback of the running operation. */
    fun finished(status: Int) {
        val op = current ?: return
        if (status != 0) return fail(status)
        handler.removeCallbacks(timeout)
        current = null
        op.done()
        next()
    }

    fun clear() {
        handler.removeCallbacks(timeout)
        current = null
        waiting.clear()
    }

    private fun next() {
        if (current != null) return
        val op = waiting.removeFirstOrNull() ?: return
        current = op
        handler.postDelayed(timeout, 10_000)
        if (!op.start()) fail(STATUS_NOT_STARTED)
    }

    private fun fail(status: Int) {
        clear()
        onFailure(status)
    }

    private companion object {
        const val STATUS_TIMEOUT = -1
        const val STATUS_NOT_STARTED = -2
    }
}
