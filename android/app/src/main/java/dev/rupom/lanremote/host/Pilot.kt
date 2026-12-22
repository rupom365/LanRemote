package dev.rupom.lanremote.host

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.UiAutomation
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import dev.rupom.lanremote.BuildConfig
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import kotlin.system.exitProcess

/**
 * Direct control: a small process that ADB starts with the "shell" identity, the way scrcpy does.
 * It can mirror the display and inject input without screen casting or Accessibility.
 *
 * It opens no port. It hands one binder to the app and answers only calls from the app's own UID.
 * The app does the encoding, networking and sign-in, so a viewer can never reach this process.
 *
 * Runs with `CLASSPATH=<apk> app_process / dev.rupom.lanremote.host.Pilot`.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
internal object Pilot {
    private const val SHELL = "com.android.shell"
    private const val APP = BuildConfig.APPLICATION_ID
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val context by lazy(::shellContext)
    private var appUid = -1
    private var installed = 0L

    @JvmStatic fun main(args: Array<String>) {
        if (Process.myUid() != Process.SHELL_UID && Process.myUid() != 0) {
            System.err.println("Start this with adb shell.")
            exitProcess(1)
        }
        @Suppress("DEPRECATION") Looper.prepareMainLooper()
        appUid = context.packageManager.getApplicationInfo(APP, 0).uid
        installed = context.packageManager.getPackageInfo(APP, 0).lastUpdateTime
        allowFallback()
        // An earlier helper may have ended while the panel was off.
        if (context.getSystemService(android.os.PowerManager::class.java).isInteractive) Panel.set(true)
        attach()
        println("LanRemote direct control is running.")
        Looper.loop()
    }

    /** Grants that let the app recover by itself when this process is gone, for example after a restart. */
    private fun allowFallback() {
        run("pm", "grant", APP, "android.permission.WRITE_SECURE_SETTINGS")
        run("appops", "set", APP, "PROJECT_MEDIA", "allow")
    }
    private fun run(vararg command: String) {
        runCatching { ProcessBuilder(*command).redirectErrorStream(true).start().apply { inputStream.readBytes() }.waitFor() }
    }

    /** Android reports the end of a process only while its binder is still referenced here. */
    private var app: IBinder? = null

    /** Waits for the app to run, gives it the binder, and starts over when the app's process ends. */
    private fun attach() {
        val reply = runCatching { if (appRunning()) callApp(Bundle().apply { putBinder("pilot", Service) }) else null }
            .onFailure { System.err.println("Could not reach the app: $it") }.getOrNull()
        val app = reply?.getBinder("app")
        this.app = app
        if (app == null || runCatching { app.linkToDeath({ main.post { ended(app) } }, 0) }.isFailure) attachLater()
    }
    private fun ended(app: IBinder) {
        // Reading the field also keeps R8 from removing it as unused, and the reference with it.
        if (this.app !== app) return
        this.app = null
        Service.hide()
        Service.lift()
        Service.light()
        Service.awake(false)
        Sound.stop()
        attachLater()
    }
    private fun attachLater() {
        // The app was removed, so there is nothing left to serve.
        if (runCatching { context.packageManager.getApplicationInfo(APP, 0) }.isFailure) exitProcess(0)
        main.postDelayed(::attach, 1500)
    }

    private val activities by lazy {
        Class.forName("android.app.IActivityManager\$Stub").getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder("activity"))!!
    }
    private fun binder(name: String) = Class.forName("android.os.ServiceManager")
        .getMethod("getService", String::class.java).invoke(null, name) as IBinder

    private val gone by lazy {
        runCatching { android.app.ActivityManager::class.java.getField("PROCESS_STATE_NONEXISTENT").getInt(null) }.getOrDefault(20)
    }
    /** Asking for the provider would start the app. Only talk to it while it already runs. */
    private fun appRunning(): Boolean = try {
        val state = activities.javaClass.getMethod("getUidProcessState", Int::class.java, String::class.java)
            .invoke(activities, appUid, SHELL) as Int
        state in 0 until gone
    } catch (_: ReflectiveOperationException) { true }

    private fun callApp(extras: Bundle): Bundle? {
        val authority = "$APP.pilot"
        val token = Binder()
        val get = activities.javaClass.methods.first { it.name == "getContentProviderExternal" }
        val holder = (if (get.parameterTypes.size == 4) get.invoke(activities, authority, 0, token, "lanremote")
            else get.invoke(activities, authority, 0, token)) ?: return null
        try {
            val provider = holder.javaClass.getField("provider").get(holder) ?: return null
            val call = provider.javaClass.methods.filter { it.name == "call" }.maxBy { it.parameterTypes.size }
            // The argument list grew over the years: caller, [attribution,] [authority,] method, argument, extras.
            val words = ArrayDeque(when (call.parameterTypes.count { it == String::class.java }) {
                5 -> listOf(SHELL, null, authority, "attach", null)
                4 -> listOf(SHELL, authority, "attach", null)
                3 -> if (call.parameterTypes[0] == String::class.java) listOf(SHELL, "attach", null) else listOf(authority, "attach", null)
                else -> error("Unknown provider call")
            })
            val values = call.parameterTypes.map { type ->
                when (type) {
                    String::class.java -> words.removeFirst()
                    Bundle::class.java -> extras
                    else -> if (Build.VERSION.SDK_INT >= 31) shellSource() else error("Unknown provider call")
                }
            }
            return call.invoke(provider, *values.toTypedArray()) as Bundle?
        } finally {
            runCatching { activities.javaClass.getMethod("removeContentProviderExternal", String::class.java, IBinder::class.java).invoke(activities, authority, token) }
        }
    }

    @RequiresApi(31) private fun shellSource() =
        android.content.AttributionSource.Builder(Process.myUid()).setPackageName(SHELL).build()

    /** Framework classes need a context whose package belongs to this UID. */
    private fun shellContext(): Context {
        val type = Class.forName("android.app.ActivityThread")
        val thread = type.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        type.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, thread)
        type.getDeclaredField("mSystemThread").apply { isAccessible = true }.setBoolean(thread, true)
        // Some Samsung phones read the configuration through this thread, and it would not be there yet.
        if (Build.VERSION.SDK_INT >= 31) runCatching {
            val controller = Class.forName("android.app.ConfigurationController")
                .getDeclaredConstructor(Class.forName("android.app.ActivityThreadInternal")).apply { isAccessible = true }.newInstance(thread)
            type.getDeclaredField("mConfigurationController").apply { isAccessible = true }.set(thread, controller)
        }.onFailure { System.err.println("No configuration controller: $it") }
        val system = type.getDeclaredMethod("getSystemContext").apply { isAccessible = true }.invoke(thread) as Context
        return object : ContextWrapper(system) {
            override fun getPackageName() = SHELL
            override fun getOpPackageName() = SHELL
            override fun getApplicationContext() = this
            @RequiresApi(31) override fun getAttributionSource() = shellSource()
            override fun getDeviceId() = 0
        }
    }

    private object Service : IPilot.Stub() {
        private var screen: Mirror? = null
        private var target: Surface? = null
        private var touching = intArrayOf()
        private var touchX = floatArrayOf()
        private var touchY = floatArrayOf()
        private var touchDown = 0L

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (getCallingUid() != appUid) throw SecurityException("Only LanRemote may use direct control")
            return super.onTransact(code, data, reply, flags)
        }
        override fun version() = installed

        @Synchronized override fun show(surface: Surface, width: Int, height: Int): Boolean = own {
            try {
                (screen ?: openMirror(surface, width, height).also { screen = it }).show(surface, width, height)
                target?.release()
                target = surface
                true
            } catch (e: Exception) {
                System.err.println("Mirror failed: $e")
                false
            }
        }
        @Synchronized override fun hide() = own { screen?.hide(); target?.release(); target = null }

        override fun canInject() = own {
            val now = SystemClock.uptimeMillis()
            // An unknown key does nothing, but it passes the same permission check as a touch.
            Input.send(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_UNKNOWN, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                InputDevice.SOURCE_KEYBOARD), wait = true)
        }
        override fun touch(action: Int, downTime: Long, ids: IntArray, x: FloatArray, y: FloatArray) = own {
            if (ids.isEmpty() || ids.size > 10 || x.size != ids.size || y.size != ids.size) return@own
            val kind = action and MotionEvent.ACTION_MASK
            touching = if (kind == MotionEvent.ACTION_UP || kind == MotionEvent.ACTION_CANCEL) intArrayOf() else ids
            touchX = x; touchY = y; touchDown = downTime
            if (kind == MotionEvent.ACTION_POINTER_UP) {
                val gone = action shr MotionEvent.ACTION_POINTER_INDEX_SHIFT
                touching = ids.filterIndexed { i, _ -> i != gone }.toIntArray()
                touchX = x.filterIndexed { i, _ -> i != gone }.toFloatArray()
                touchY = y.filterIndexed { i, _ -> i != gone }.toFloatArray()
            }
            motion(action, downTime, ids, x, y)
        }
        /** The app died in the middle of a touch. */
        fun lift() {
            if (touching.isNotEmpty()) motion(MotionEvent.ACTION_CANCEL, touchDown, touching, touchX, touchY)
            touching = intArrayOf()
        }
        private fun motion(action: Int, downTime: Long, ids: IntArray, x: FloatArray, y: FloatArray) {
            val lifted = action and MotionEvent.ACTION_MASK == MotionEvent.ACTION_UP
            val pointers = Array(ids.size) { MotionEvent.PointerProperties().apply { id = ids[it]; toolType = MotionEvent.TOOL_TYPE_FINGER } }
            val points = Array(ids.size) { i ->
                MotionEvent.PointerCoords().apply { this.x = x[i]; this.y = y[i]; pressure = if (lifted) 0f else 1f; size = 1f }
            }
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, ids.size, pointers, points, 0, 0, 1f, 1f,
                0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            Input.send(event)
            event.recycle()
        }

        override fun key(code: Int, meta: Int) = own {
            val now = SystemClock.uptimeMillis()
            for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP))
                Input.send(KeyEvent(now, now, action, code, 0, meta, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        }
        override fun text(value: String) = own {
            val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(value.toCharArray())
            if (events != null && value.length <= 64) {
                events.forEach { Input.send(it) }
            } else {
                // Characters without a key, and long pastes, go through the clipboard.
                clipboard.setPrimaryClip(ClipData.newPlainText(null, value))
                key(KeyEvent.KEYCODE_PASTE, 0)
            }
        }
        override fun under(x: Int, y: Int) = own { Pointer.under(x, y) }
        override fun notifications() = own { Pilot.run("cmd", "statusbar", "expand-notifications") }
        private var dark = false
        override fun panel(on: Boolean) = own { Panel.set(on).also { if (it) dark = !on } }
        /** Nobody is left who could switch the panel on again. */
        fun light() { if (dark && Panel.set(true)) dark = false }

        override fun replace() = own {
            light()
            val apk = context.packageManager.getApplicationInfo(APP, 0).sourceDir
            ProcessBuilder("sh", "-c", "sleep 0.5; CLASSPATH='$apk' exec app_process / ${Pilot::class.java.name} </dev/null >/dev/null 2>&1 &").start().waitFor()
            exitProcess(0)
        }
        override fun quit() { light(); awake(false); Sound.stop(); exitProcess(0) }
        override fun sound(mode: Int): ParcelFileDescriptor? = own { if (mode == 0) { Sound.stop(); null } else Sound.start(mode == 2) }

        private val awake by lazy {
            @Suppress("DEPRECATION") // still the way to keep the screen on without a window
            context.getSystemService(android.os.PowerManager::class.java)
                .newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "LanRemote:awake").apply { setReferenceCounted(false) }
        }
        @Synchronized override fun awake(on: Boolean) = own {
            // At most a day, so a forgotten lock cannot drain the battery for good.
            runCatching { if (on) awake.acquire(24 * 60 * 60 * 1000L) else if (awake.isHeld) awake.release() }.onFailure { System.err.println("Wake lock: $it") }
            Unit
        }

        /** Permission checks inside the framework must see this process, not the app that called it. */
        private inline fun <T> own(block: () -> T): T {
            val caller = clearCallingIdentity()
            try { return block() } finally { restoreCallingIdentity(caller) }
        }
    }

    private val clipboard by lazy {
        ClipboardManager::class.java.getDeclaredConstructor(Context::class.java, Handler::class.java)
            .apply { isAccessible = true }.newInstance(context, main)
    }

    /**
     * The phone's sound, the way scrcpy takes it. From Android 13 an audio policy takes what apps play, and either keeps
     * it from the phone's speaker or lets the phone play it as well. Apps that forbid capture keep playing only on the
     * phone. On Android 11 and 12 only the first is possible: everything goes to the remote submix instead.
     */
    private object Sound {
        private const val RATE = 48_000
        private var record: AudioRecord? = null
        private var policy: Any? = null
        private var thread: Thread? = null
        private val format get() = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()

        @Synchronized fun start(both: Boolean): ParcelFileDescriptor? {
            stop()
            var pipe: Array<ParcelFileDescriptor>? = null
            try {
                val capture = if (Build.VERSION.SDK_INT >= 33) copy(both) else if (both) error("Android 13 or later") else submix()
                record = capture
                pipe = ParcelFileDescriptor.createPipe()
                capture.startRecording()
                reader(capture, pipe[1])
                return pipe[0]
            } catch (e: Exception) {
                // Whatever was built goes, so a policy that took the phone's sound cannot stay behind.
                System.err.println("No sound: $e")
                pipe?.forEach { runCatching { it.close() } }
                stop()
                return null
            }
        }
        @Synchronized private fun stopIf(capture: AudioRecord) { if (record === capture) stop() }

        private fun reader(capture: AudioRecord, write: ParcelFileDescriptor) {
            thread = Thread({
                val out = ParcelFileDescriptor.AutoCloseOutputStream(write)
                val chunk = ByteArray(RATE / 100 * 4) // 10 ms
                try {
                    while (true) {
                        val n = capture.read(chunk, 0, chunk.size)
                        if (n < 0) break
                        if (n > 0) out.write(chunk, 0, n)
                    }
                } catch (_: Exception) { // the app closed its end
                } finally {
                    runCatching { out.close() }
                    main.post { stopIf(capture) }
                }
            }, "sound").apply { isDaemon = true; start() }
        }

        /** Each part on its own: a capture that failed half way may have a policy and no recording. */
        @Synchronized fun stop() {
            record?.let { capture ->
                record = null
                runCatching { capture.stop() } // ends the blocked read
                thread?.join(500)
                runCatching { capture.release() }
            }
            thread = null
            policy?.let { p -> runCatching { AudioManager::class.java.getDeclaredMethod("unregisterAudioPolicyAsyncStatic", p.javaClass).apply { isAccessible = true }.invoke(null, p) } }
            policy = null
        }

        private fun buffer() = maxOf(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT), RATE / 10 * 4)

        @SuppressLint("MissingPermission", "WrongConstant") // the shell may capture the phone's output, a system source
        private fun submix(): AudioRecord {
            check(Build.VERSION.SDK_INT >= 30) { "Android 11 or later" }
            val builder = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX).setAudioFormat(format)
                .setBufferSizeInBytes(buffer())
            if (Build.VERSION.SDK_INT >= 31) builder.setContext(context)
            return builder.build().also { check(it.state == AudioRecord.STATE_INITIALIZED) { "not initialized" } }
        }

        private fun copy(both: Boolean): AudioRecord {
            check(Build.VERSION.SDK_INT >= 33) { "Android 13 or later" }
            fun type(name: String) = Class.forName("android.media.audiopolicy.$name")
            val rules = type("AudioMixingRule\$Builder").getConstructor().newInstance()
            rules.javaClass.getMethod("setTargetMixRole", Int::class.java).invoke(rules, 0) // the players
            for (usage in intArrayOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN))
                rules.javaClass.getMethod("addRule", AudioAttributes::class.java, Int::class.java)
                    .invoke(rules, AudioAttributes.Builder().setUsage(usage).build(), 1) // match the usage
            val rule = rules.javaClass.getMethod("build").invoke(rules)
            val mixes = type("AudioMix\$Builder").getConstructor(type("AudioMixingRule")).newInstance(rule)
            mixes.javaClass.getMethod("setFormat", AudioFormat::class.java).invoke(mixes, format)
            mixes.javaClass.getMethod("setRouteFlags", Int::class.java).invoke(mixes, if (both) 3 else 2) // loop back, and maybe render on the phone
            val mix = mixes.javaClass.getMethod("build").invoke(mixes)
            val policies = type("AudioPolicy\$Builder").getConstructor(Context::class.java).newInstance(context)
            policies.javaClass.getMethod("addMix", type("AudioMix")).invoke(policies, mix)
            val made = policies.javaClass.getMethod("build").invoke(policies)
            val result = AudioManager::class.java.getDeclaredMethod("registerAudioPolicyStatic", type("AudioPolicy")).apply { isAccessible = true }.invoke(null, made) as Int
            check(result == 0) { "policy refused: $result" }
            policy = made
            return made.javaClass.getMethod("createAudioRecordSink", type("AudioMix")).invoke(made, mix) as AudioRecord
        }
    }

    private object Input {
        private val manager: Any = runCatching {
            Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null)
        }.getOrNull() ?: Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null)!!
        private val inject: Method = manager.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.java)

        fun send(event: InputEvent, wait: Boolean = false): Boolean =
            try { inject.invoke(manager, event, if (wait) 2 else 0) as Boolean } catch (_: ReflectiveOperationException) { false }
    }

    /** Looks up items through UiAutomation, the interface of Android's own test tools. Connected only while it is used. */
    private object Pointer {
        private const val IDLE = 5_000L
        private var ui: UiAutomation? = null
        private var budget = 0
        private val release = Runnable { close() }
        private val looper by lazy { HandlerThread("pointer").apply { start() }.looper }

        @Synchronized fun under(x: Int, y: Int): String = try {
            main.removeCallbacks(release)
            main.postDelayed(release, IDLE)
            val fresh = ui == null
            val ui = ui ?: open().also { ui = it }
            // Without events there is nothing that would tell the cache about changes.
            if (Build.VERSION.SDK_INT >= 34) ui.clearCache()
            budget = 500
            var found = find(ui, x, y)
            // A new connection sees nothing for a moment. A single question, such as after a tap, would get nothing.
            for (i in 0 until 8) {
                if (!fresh || found.isNotEmpty()) break
                SystemClock.sleep(60)
                if (Build.VERSION.SDK_INT >= 34) ui.clearCache()
                budget = 500
                found = find(ui, x, y)
            }
            found
        } catch (e: Exception) {
            System.err.println("Pointer lookup failed: $e")
            close()
            ""
        }
        @Synchronized private fun close() {
            val old = ui ?: return
            ui = null
            runCatching { UiAutomation::class.java.getMethod("disconnect").invoke(old) }
        }
        private fun open(): UiAutomation {
            val link = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance()
            // On disconnecting, it would set the screen rotation back to how it was on connecting, and so undo what
            // the owner changed. It uses the window manager for nothing else. Without this there is no lookup at all.
            val windows = Class.forName("android.view.IWindowManager")
            link.javaClass.getDeclaredField("mWindowManager").apply { isAccessible = true }
                .set(link, Proxy.newProxyInstance(windows.classLoader, arrayOf(windows)) { _, method, _ ->
                    when (method.returnType) {
                        Boolean::class.javaPrimitiveType -> false
                        Int::class.javaPrimitiveType -> 0
                        else -> null
                    }
                })
            try {
                val next = UiAutomation::class.java.getConstructor(Looper::class.java, Class.forName("android.app.IUiAutomationConnection"))
                    .newInstance(looper, link)
                UiAutomation::class.java.getMethod("connect", Int::class.java).invoke(next, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
                next.serviceInfo = next.serviceInfo.apply {
                    flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                    // Apps need not report anything, so this costs them nothing between lookups.
                    if (Build.VERSION.SDK_INT >= 34) eventTypes = 0
                }
                return next
            } catch (e: Exception) {
                runCatching { link.javaClass.getMethod("disconnect").invoke(link) }
                throw e
            }
        }

        private fun find(ui: UiAutomation, x: Int, y: Int): String {
            val area = Rect()
            for (window in ui.windows) { // topmost first
                window.getBoundsInScreen(area)
                if (!area.contains(x, y)) continue
                val item = window.root?.let { item(it, x, y, 0) }
                if (item != null) {
                    item.getBoundsInScreen(area)
                    val kind = if (item.isEditable) "text" else if (slides(item)) "slide" else "click"
                    return "$kind ${area.left} ${area.top} ${area.right} ${area.bottom}"
                }
                // Bars and bubbles are often larger than what they show. An app window hides what is behind it.
                if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION) break
            }
            return ""
        }
        /** The innermost item at the point that reacts to a finger. */
        private fun item(node: AccessibilityNodeInfo, x: Int, y: Int, depth: Int): AccessibilityNodeInfo? {
            val area = Rect()
            if (depth < 60) for (i in node.childCount - 1 downTo 0) {
                if (--budget < 0) break
                val child = node.getChild(i) ?: continue
                child.getBoundsInScreen(area)
                // Google's slider says that it is invisible, because only its thumbs are meant to be read out.
                if ((child.isVisibleToUser || slides(child)) && area.contains(x, y)) item(child, x, y, depth + 1)?.let { return it }
            }
            return node.takeIf { it.isEnabled && (it.isEditable || it.isClickable || it.isLongClickable || it.isCheckable || slides(it)) }
        }
        private fun slides(node: AccessibilityNodeInfo) = node.className == "android.widget.SeekBar" ||
            node.rangeInfo != null && AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS in node.actionList
    }

    private interface Mirror {
        fun show(surface: Surface, width: Int, height: Int)
        fun hide()
    }
    private fun openMirror(surface: Surface, width: Int, height: Int): Mirror {
        val create = DisplayManager::class.java.methods.firstOrNull {
            it.name == "createVirtualDisplay" && Modifier.isStatic(it.modifiers) && it.parameterTypes.size == 5
        }
        val display = create?.let { runCatching { it.invoke(null, "LanRemote", width, height, 0, surface) as VirtualDisplay? }.getOrNull() }
        return if (display != null) DisplayMirror(display) else SurfaceMirror()
    }

    private class DisplayMirror(private val display: VirtualDisplay) : Mirror {
        override fun show(surface: Surface, width: Int, height: Int) {
            display.resize(width, height, 1)
            display.surface = surface
        }
        override fun hide() { display.surface = null }
    }

    /** Android 8 to 9, and builds that lack the hidden DisplayManager method. */
    private class SurfaceMirror : Mirror {
        private val control = Class.forName("android.view.SurfaceControl")
        private var token: IBinder? = null
        override fun show(surface: Surface, width: Int, height: Int) {
            val token = token ?: (control.getMethod("createDisplay", String::class.java, Boolean::class.java)
                .invoke(null, "LanRemote", false) as IBinder).also { token = it }
            val size = android.graphics.Point()
            @Suppress("DEPRECATION") context.getSystemService(DisplayManager::class.java).getDisplay(0).getRealSize(size)
            val rect = Rect::class.java
            control.getMethod("openTransaction").invoke(null)
            try {
                control.getMethod("setDisplaySurface", IBinder::class.java, Surface::class.java).invoke(null, token, surface)
                control.getMethod("setDisplayProjection", IBinder::class.java, Int::class.java, rect, rect)
                    .invoke(null, token, 0, Rect(0, 0, size.x, size.y), Rect(0, 0, width, height))
                control.getMethod("setDisplayLayerStack", IBinder::class.java, Int::class.java).invoke(null, token, 0)
            } finally { control.getMethod("closeTransaction").invoke(null) }
        }
        override fun hide() {
            token?.let { control.getMethod("destroyDisplay", IBinder::class.java).invoke(null, it) }
            token = null
        }
    }

    private object Panel {
        fun set(on: Boolean): Boolean = try {
            if (Build.VERSION.SDK_INT >= 35) {
                val global = Class.forName("android.hardware.display.DisplayManagerGlobal")
                // Android 15 takes on or off, Android 16 a display state.
                val request = global.methods.first { it.name == "requestDisplayPower" && it.parameterTypes.size == 2 }
                val value: Any = if (request.parameterTypes[1] == Boolean::class.javaPrimitiveType) on else if (on) 2 else 1
                request.invoke(global.getMethod("getInstance").invoke(null), 0, value) as Boolean
            } else {
                val control = Class.forName("android.view.SurfaceControl")
                val token = if (Build.VERSION.SDK_INT >= 34) physicalDisplay()
                    else if (Build.VERSION.SDK_INT >= 29) control.getMethod("getInternalDisplayToken").invoke(null)
                    else control.getMethod("getBuiltInDisplay", Int::class.java).invoke(null, 0)
                control.getMethod("setDisplayPowerMode", IBinder::class.java, Int::class.java).invoke(null, token, if (on) 2 else 0)
                true
            }
        } catch (e: Exception) {
            System.err.println("Panel power failed: $e")
            false
        }
        /** Android 14 moved this into the system server's own library. */
        private fun physicalDisplay(): Any? {
            val loader = Class.forName("com.android.internal.os.ClassLoaderFactory").getDeclaredMethod("createClassLoader",
                String::class.java, String::class.java, String::class.java, ClassLoader::class.java, Int::class.java, Boolean::class.java, String::class.java)
                .invoke(null, "/system/framework/services.jar", null, null, ClassLoader.getSystemClassLoader(), 0, true, null) as ClassLoader
            val type = loader.loadClass("com.android.server.display.DisplayControl")
            Runtime::class.java.getDeclaredMethod("loadLibrary0", Class::class.java, String::class.java)
                .apply { isAccessible = true }.invoke(Runtime.getRuntime(), type, "android_servers")
            val id = (type.getMethod("getPhysicalDisplayIds").invoke(null) as LongArray)[0]
            return type.getMethod("getPhysicalDisplayToken", Long::class.java).invoke(null, id)
        }
    }
}
