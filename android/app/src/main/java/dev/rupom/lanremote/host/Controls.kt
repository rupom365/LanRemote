package dev.rupom.lanremote.host

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/** Carries out what the signed-in viewer does, through direct control or else Accessibility. */
internal object Controls {
    private val input by lazy {
        Handler(HandlerThread("phone-input", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }.looper)
    }
    /** Only true during a session that may control the phone. Checked on the input thread for every message. */
    @Volatile var allowed = false
    val available get() = Direct.injects || GestureService.available
    val typing get() = Direct.injects || (GestureService.available && Build.VERSION.SDK_INT >= 33)

    private var downTime = 0L
    private val fingers = Fingers { action, ids, x, y ->
        if (action == 0) downTime = SystemClock.uptimeMillis()
        pilot { touch(action, downTime, ids, x, y) }
    }

    /** Can be called from any thread. Order is preserved. */
    fun submit(context: Context, text: String, width: Int, height: Int) {
        input.post { if (allowed) handle(context, text, width, height) }
    }
    /** Lifts every finger, even though the session has ended. */
    fun release() { input.post { fingers.release(); GestureService.current?.release() } }

    private val looking = Executors.newSingleThreadExecutor { Thread(it, "phone-pointer").apply { isDaemon = true } }
    private val point = AtomicReference<String?>()

    /**
     * Answers what is under the viewer's mouse, so its cursor can match. Separate from input, because a busy app
     * may take long to answer. Only the latest question counts.
     */
    fun look(text: String, width: Int, height: Int, reply: (String) -> Unit) {
        if (Direct.pilot == null || point.getAndSet(text) != null) return
        looking.execute {
            val parts = point.getAndSet(null)?.split(' ') ?: return@execute
            if (!allowed || parts.size != 3 || width < 2 || height < 2) return@execute
            val x = position(parts[1], width)?.toInt() ?: return@execute
            val y = position(parts[2], height)?.toInt() ?: return@execute
            val found = runCatching { Direct.pilot?.under(x, y) }.getOrNull().orEmpty().split(' ')
            val box = found.drop(1).mapNotNull(String::toIntOrNull)
            reply(if (box.size != 4) "o" else "o ${found[0]} " + box.mapIndexed { i, v ->
                String.format(Locale.ROOT, "%.4f", v.toFloat() / if (i % 2 == 0) width else height)
            }.joinToString(" "))
        }
    }

    private inline fun pilot(block: IPilot.() -> Unit) {
        try { Direct.pilot?.block() } catch (e: android.os.RemoteException) { Log.w("Controls", "The helper went away", e) }
    }

    private fun handle(context: Context, text: String, width: Int, height: Int) {
        val parts = text.split(' ', limit = 4)
        when (parts[0]) {
            "d", "m", "u" -> {
                if (parts.size != 4) return
                val id = parts[1].toIntOrNull()?.takeIf { it in 0..9 } ?: return
                val x = position(parts[2], width) ?: return
                val y = position(parts[3], height) ?: return
                if (!Direct.injects) return GestureService.current?.touch(parts[0], id, x.toInt(), y.toInt()) ?: Unit
                when (parts[0]) { "d" -> fingers.down(id, x, y); "m" -> fingers.move(id, x, y); else -> fingers.up(id, x, y) }
            }
            "c" -> { fingers.release(); GestureService.current?.release() }
            "vol+", "vol-" -> context.getSystemService(AudioManager::class.java)?.adjustSuggestedStreamVolume(
                if (parts[0] == "vol+") AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                AudioManager.USE_DEFAULT_STREAM_TYPE, AudioManager.FLAG_SHOW_UI)
            "t" -> if (text.length > 2) text.substring(2).let { value ->
                if (Direct.injects) pilot { text(value) } else GestureService.current?.type(value)
            }
            "k" -> if (parts.size == 3) key(parts[1], parts[2].toIntOrNull() ?: 0)
            "back", "home", "recent", "shade", "sleep" ->
                if (!Direct.injects) GestureService.current?.global(parts[0])
                else if (parts[0] == "shade") pilot { notifications() }
                else pilot { key(BUTTONS.getValue(parts[0]), 0) }
            "panel" -> if (parts.size == 2) pilot { panel(parts[1] != "0") }
        }
    }
    private fun position(v: String, size: Int) = v.toFloatOrNull()?.takeIf { it in 0f..1f }?.let { it * (size - 1) }

    private fun key(name: String, flags: Int) {
        if (!Direct.injects) { GestureService.current?.key(name, flags); return }
        EDITS[name]?.let { (code, meta) -> return pilot { key(code, meta) } }
        KEYS[name]?.let { code -> pilot { key(code, meta(flags)) } }
    }
    fun meta(flags: Int) = (if (flags and 1 != 0) KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else 0) or
        (if (flags and 2 != 0) KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON else 0)

    private val BUTTONS = mapOf("back" to KeyEvent.KEYCODE_BACK, "home" to KeyEvent.KEYCODE_HOME,
        "recent" to KeyEvent.KEYCODE_APP_SWITCH, "sleep" to KeyEvent.KEYCODE_SLEEP)
    val KEYS = mapOf(
        "Enter" to KeyEvent.KEYCODE_ENTER, "Backspace" to KeyEvent.KEYCODE_DEL,
        "Delete" to KeyEvent.KEYCODE_FORWARD_DEL, "Tab" to KeyEvent.KEYCODE_TAB,
        "ArrowLeft" to KeyEvent.KEYCODE_DPAD_LEFT, "ArrowRight" to KeyEvent.KEYCODE_DPAD_RIGHT,
        "ArrowUp" to KeyEvent.KEYCODE_DPAD_UP, "ArrowDown" to KeyEvent.KEYCODE_DPAD_DOWN,
        "Home" to KeyEvent.KEYCODE_MOVE_HOME, "End" to KeyEvent.KEYCODE_MOVE_END,
        "PageUp" to KeyEvent.KEYCODE_PAGE_UP, "PageDown" to KeyEvent.KEYCODE_PAGE_DOWN)
    private val EDITS = mapOf("selectAll" to (KeyEvent.KEYCODE_A to meta(2)), "copy" to (KeyEvent.KEYCODE_C to meta(2)),
        "cut" to (KeyEvent.KEYCODE_X to meta(2)), "undo" to (KeyEvent.KEYCODE_Z to meta(2)), "redo" to (KeyEvent.KEYCODE_Z to meta(3)))
}
