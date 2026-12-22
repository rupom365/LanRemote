package dev.rupom.lanremote.host

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.accessibilityservice.InputMethod
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi

/** Injects what a signed-in viewer does on phones without direct control. No window content, event subscription or background listener. */
class GestureService : AccessibilityService() {
    private val strokes = HashMap<Int, StrokeDescription>()
    private val touches = TouchStream(::inject)
    private var keyed = false

    /** Runs on [input]. Segments are short, so the app underneath sees the finger move live. */
    private fun inject(parts: List<TouchStream.Segment>): Boolean {
        val gesture = GestureDescription.Builder()
        // Android cancels a gesture that continues one finger and lands another in the same instant.
        val landing = if (parts.any { !it.begins }) 1L else 0L
        try {
            for (part in parts) {
                val path = Path().apply {
                    moveTo(part.from.x.toFloat(), part.from.y.toFloat())
                    if (part.from != part.to) lineTo(part.to.x.toFloat(), part.to.y.toFloat())
                }
                val time = if (part.begins && part.ends) TAP_MS else SEGMENT_MS
                val previous = strokes.remove(part.id)
                val stroke = if (part.begins || previous == null) StrokeDescription(path, landing, time - landing, !part.ends)
                    else previous.continueStroke(path, 0, time, !part.ends)
                if (!part.ends) strokes[part.id] = stroke
                gesture.addStroke(stroke)
            }
            val callback = object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription) = touches.completed()
                override fun onCancelled(g: GestureDescription) { strokes.clear(); touches.cancelled() }
            }
            if (dispatchGesture(gesture.build(), callback, input)) return true
        } catch (_: IllegalArgumentException) { /* outside the display, for example during rotation */ }
        strokes.clear()
        return false
    }

    // Called on the thread of [Controls], which also receives the results.
    internal fun touch(kind: String, id: Int, x: Int, y: Int) {
        val at = TouchStream.Point(x, y)
        when (kind) { "d" -> touches.down(id, at); "m" -> touches.move(id, at); else -> touches.up(id, at) }
    }
    internal fun release() = touches.release()
    internal fun global(name: String) {
        performGlobalAction(when (name) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recent" -> GLOBAL_ACTION_RECENTS
            "shade" -> GLOBAL_ACTION_NOTIFICATIONS
            else -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_LOCK_SCREEN else return
        })
    }
    internal fun type(text: String) { if (Build.VERSION.SDK_INT >= 33) commit(text) }
    internal fun key(name: String, flags: Int) { if (Build.VERSION.SDK_INT >= 33) press(name, flags) }

    // These reach only the text field that has focus. Nothing here reads what is in it.
    @RequiresApi(33) private fun commit(text: String) {
        val field = inputMethod?.currentInputConnection ?: return
        settle(field)
        field.commitText(text, 1, null)
    }
    /**
     * Apps put key events in a second queue, so text sent right after Backspace would overtake it.
     * A call that returns a value waits until the key is in line. The value itself is not used.
     */
    @RequiresApi(33) private fun settle(field: InputMethod.AccessibilityInputConnection) {
        if (keyed) field.getCursorCapsMode(0)
        keyed = false
    }
    @RequiresApi(33) private fun press(name: String, flags: Int) {
        val field = inputMethod?.currentInputConnection ?: return
        EDITS[name]?.let { settle(field); return field.performContextMenuAction(it) }
        val code = Controls.KEYS[name] ?: return
        val meta = Controls.meta(flags)
        val now = SystemClock.uptimeMillis()
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP))
            field.sendKeyEvent(KeyEvent(now, now, action, code, 0, meta))
        keyed = true
    }

    override fun onServiceConnected() { current = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit
    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }

    companion object {
        private const val SEGMENT_MS = 4L
        private const val TAP_MS = 20L
        private val EDITS = mapOf("selectAll" to android.R.id.selectAll, "copy" to android.R.id.copy,
            "cut" to android.R.id.cut, "undo" to android.R.id.undo, "redo" to android.R.id.redo)

        private val input by lazy { Handler(checkNotNull(Looper.myLooper())) }
        @Volatile internal var current: GestureService? = null
            private set
        val available get() = current != null
    }
}
