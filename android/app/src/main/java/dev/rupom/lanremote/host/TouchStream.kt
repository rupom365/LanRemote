package dev.rupom.lanremote.host

/**
 * Turns live pointer events into gesture segments while the finger is still moving.
 *
 * Android accepts one gesture at a time and reports when it has been injected, so this keeps a
 * single segment in flight and folds every movement that arrives meanwhile into the next one.
 * A slow device therefore skips intermediate points and never falls behind the pointer.
 * Not thread safe.
 */
internal class TouchStream(private val dispatch: (List<Segment>) -> Boolean) {
    /** Whole pixels. A continued stroke must start exactly where the last one ended. */
    data class Point(val x: Int, val y: Int)
    data class Segment(val id: Int, val from: Point, val to: Point, val begins: Boolean, val ends: Boolean)
    private class Event(val kind: Char, val id: Int, var at: Point)
    private class Part(val from: Point, var to: Point, val begins: Boolean, var ends: Boolean = false)

    private val queue = ArrayDeque<Event>()
    private val down = LinkedHashMap<Int, Point>()
    private var busy = false

    fun down(id: Int, at: Point) = add(Event('d', id, at))
    fun move(id: Int, at: Point) {
        val last = queue.lastOrNull { it.id == id }
        if (last?.kind == 'm') last.at = at else add(Event('m', id, at))
    }
    fun up(id: Int, at: Point) = add(Event('u', id, at))

    /** Lifts everything. Use when the viewer leaves or loses focus. */
    fun release() {
        queue.clear()
        for ((id, at) in down) queue.add(Event('u', id, at))
        pump()
    }
    fun completed() { busy = false; pump() }
    /** Android ended the gesture, for example because someone touched the phone. */
    fun cancelled() { busy = false; down.clear(); pump() }

    private fun add(event: Event) {
        // Nobody taps this far ahead of the phone. Start over instead of replaying a backlog.
        if (queue.size >= 64) return release()
        queue.add(event)
        pump()
    }

    private fun pump() {
        while (!busy && queue.isNotEmpty()) {
            val parts = LinkedHashMap<Int, Part>()
            for ((id, at) in down) parts[id] = Part(at, at, false)
            var changed = false
            while (queue.isNotEmpty()) {
                val event = queue.first()
                val part = parts[event.id]
                // A finger that lifts must reach the app before the next one lands, or a
                // double tap would look like two fingers.
                if (event.kind == 'd' && changed && (part != null || parts.values.any { it.ends })) break
                queue.removeFirst()
                if (event.kind == 'd') {
                    if (part != null || parts.size >= 10) continue
                    parts[event.id] = Part(event.at, event.at, true)
                } else {
                    if (part == null || part.ends) continue
                    part.to = event.at
                    if (event.kind == 'u') part.ends = true
                }
                changed = true
            }
            // Android reports a segment in which nothing happens as cancelled, yet leaves the fingers down.
            if (parts.values.none { it.begins || it.ends || it.from != it.to }) continue
            down.clear()
            for ((id, part) in parts) if (!part.ends) down[id] = part.to
            busy = true
            if (!dispatch(parts.map { (id, p) -> Segment(id, p.from, p.to, p.begins, p.ends) })) {
                busy = false
                down.clear()
            }
        }
    }
}
