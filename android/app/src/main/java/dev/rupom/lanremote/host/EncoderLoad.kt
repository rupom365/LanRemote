package dev.rupom.lanremote.host

/** Decides from the capture-to-encoded delay how hard to drive the encoder. Times are in microseconds. */
internal class EncoderLoad {
    enum class Action { NONE, SKIP, LOWER, RAISE }

    private var late = 0
    private var quietUntil = 0L
    private var calmSince = 0L
    private var patience = PATIENCE
    private val skips = ArrayDeque<Long>()

    fun encoded(delay: Long, now: Long): Action {
        if (calmSince == 0L) started(now)
        // One late frame is a hiccup, such as an app launching. Several in a row are a queue.
        late = if (delay > LATE) late + 1 else 0
        if (now < quietUntil) return Action.NONE
        if (late >= 3) {
            late = 0
            quietUntil = now + SETTLE
            calmSince = now
            skips.addLast(now)
            while (now - skips.first() > WINDOW) skips.removeFirst()
            if (skips.size < 3) return Action.SKIP
            skips.clear()
            // Each failed attempt at this quality makes the next one wait twice as long.
            refused()
            return Action.LOWER
        }
        if (now - calmSince < patience) return Action.NONE
        calmSince = now
        return Action.RAISE
    }

    /** The device would not run at this quality. */
    fun refused() { patience = (patience * 2).coerceAtMost(PATIENCE * 32) }

    /** A new encoder is running. Its first frames are slow for reasons of their own. */
    fun started(now: Long) {
        late = 0
        skips.clear()
        calmSince = now
        quietUntil = now + START
    }

    companion object {
        const val LATE = 70_000L
        const val SETTLE = 250_000L
        const val WINDOW = 3_000_000L
        const val START = 500_000L
        const val PATIENCE = 30_000_000L
    }
}
