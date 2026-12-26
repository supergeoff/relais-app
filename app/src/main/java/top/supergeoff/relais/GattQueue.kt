package top.supergeoff.relais

import android.os.Handler

/** One GATT operation at a time, each with a time limit. All calls come on [handler]. */
class GattQueue(private val handler: Handler, private val onFailure: (status: Int) -> Unit) {
    private class Op(val start: () -> Boolean, val refused: (() -> Unit)?, val done: () -> Unit)

    private val waiting = ArrayDeque<Op>()
    private var current: Op? = null
    private val timeout = Runnable { fail(STATUS_TIMEOUT) }

    /**
     * An operation with [refused] may be lost: when it is not taken or ends badly, [refused] is told and the
     * queue goes on. Without it, that is a failure of the link. No answer at all always is one.
     */
    fun add(start: () -> Boolean, refused: (() -> Unit)? = null, done: () -> Unit = {}) {
        waiting.addLast(Op(start, refused, done))
        next()
    }

    /** To call from the GATT callback of the running operation. */
    fun finished(status: Int) {
        val op = current ?: return
        val refused = op.refused
        if (status != 0 && refused == null) return fail(status)
        handler.removeCallbacks(timeout)
        current = null
        if (status != 0) refused?.invoke() else op.done()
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
        if (op.start()) return
        val refused = op.refused ?: return fail(STATUS_NOT_STARTED)
        handler.removeCallbacks(timeout)
        current = null
        refused()
        next()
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
