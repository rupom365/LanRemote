package dev.rupom.lanremote

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.ActivityInfo
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.LinkProperties
import dev.rupom.lanremote.net.LanNetworks
import dev.rupom.lanremote.net.SessionCookies
import android.os.SystemClock
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.view.*
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.webkit.*
import android.widget.FrameLayout
import android.widget.ImageButton
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.*
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.lifecycle.lifecycleScope
import dev.rupom.lanremote.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ViewerActivity : AppCompatActivity() {
    private var browser: WebView? = null
    private var releaseMesh: (() -> Unit)? = null
    private var failed = false
    private val settings by lazy { AppSettings.get(this) }
    private var locked = false
    private lateinit var rotation: ImageButton
    private var controls: WebMessagePort? = null
    private var lastTouch = 0L
    private var keyboardVisible = false
    /** The other device is a phone. Its page fills the screen, turns it, and gets Android's Back. */
    private var phone = false
    private var saving = false
    private var lastInput = 0L
    /** Set while the other phone's page has not yet said that it dealt with Back. */
    private var unanswered: Runnable? = null
    private val hideRotation = Runnable {
        if (!rotation.isAccessibilityFocused) {
            rotation.animate().alpha(0f).setDuration(200).withEndAction {
                rotation.visibility = View.INVISIBLE
            }.start()
        }
    }

    private fun showRotation() {
        if (phone) return
        rotation.removeCallbacks(hideRotation)
        rotation.animate().cancel()
        rotation.alpha = 1f
        rotation.visibility = View.VISIBLE
        rotation.postDelayed(hideRotation, 2600)
    }

    private fun applyRotation() {
        if (!phone) requestedOrientation = if (locked) ActivityInfo.SCREEN_ORIENTATION_LOCKED else settings.orientation
        rotation.setImageResource(if (locked) R.drawable.ic_locked else R.drawable.ic_rotate)
        rotation.contentDescription = getString(R.string.orientation_controls) + " · " +
            getString(if (locked) R.string.unlock_orientation else R.string.lock_orientation)
        showRotation()
    }

    private fun rotationMenu() {
        val lock = if (locked) R.string.unlock_orientation else R.string.lock_orientation
        val mode = if (settings.autoRotate) R.string.follow_system else R.string.auto_rotate
        MaterialAlertDialogBuilder(this).setTitle(R.string.orientation_controls)
            .setItems(arrayOf(getString(lock), getString(mode))) { _, choice ->
                if (choice == 0) locked = !locked
                else {
                    settings.autoRotate = !settings.autoRotate
                    locked = false
                }
                applyRotation()
            }.setNegativeButton(R.string.action_cancel, null).show()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addRotationHandle(frame: FrameLayout) {
        val density = resources.displayMetrics.density
        val size = (48 * density).toInt()
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        rotation = ImageButton(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = 15 * density
                setColor(0xCD12282F.toInt())
                setStroke(1, 0x55FFFFFF)
            }
            setColorFilter(0xFFFFFFFF.toInt())
            setOnClickListener { rotationMenu() }
        }
        if (phone) rotation.visibility = View.GONE
        frame.addView(rotation, FrameLayout.LayoutParams(size, size))
        fun position() {
            val room = (frame.height - frame.paddingTop - frame.paddingBottom - size).coerceAtLeast(0)
            val clearance = if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
                70 * density else 0f
            rotation.x = if (settings.handleOnEnd) frame.width - frame.paddingRight - size - clearance
                         else frame.paddingLeft.toFloat()
            rotation.y = frame.paddingTop + room * settings.handleVertical
        }
        rotation.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> position() }
        frame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> position() }
        var startX = 0f
        var startY = 0f
        var dragging = false
        rotation.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    rotation.removeCallbacks(hideRotation)
                    rotation.animate().cancel()
                    rotation.alpha = 1f
                    startX = event.rawX
                    startY = event.rawY
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (kotlin.math.abs(event.rawX - startX) > slop ||
                        kotlin.math.abs(event.rawY - startY) > slop) dragging = true
                    if (dragging) {
                        view.x += event.x - size / 2
                        view.y += event.y - size / 2
                    }
                }
                MotionEvent.ACTION_UP -> {
                    showRotation()
                    if (dragging) {
                        settings.handleOnEnd = view.x + size / 2 > frame.width / 2
                        val room = (frame.height - frame.paddingTop - frame.paddingBottom - size).coerceAtLeast(1)
                        settings.handleVertical = (view.y - frame.paddingTop) / room
                        position()
                    } else view.performClick()
                }
                MotionEvent.ACTION_CANCEL -> { position(); showRotation() }
            }
            true
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("locked", locked)
        super.onSaveInstanceState(outState)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        volumeControlStream = AudioManager.STREAM_MUSIC
        val pc = ComputerStore.get(this).get(intent.getStringExtra("id") ?: "") ?: return finish()
        phone = pc.isPhone
        val mesh = intent.getBooleanExtra("mesh", false)
        val endpoint = if (mesh) pc.mesh ?: return finish() else pc.endpoint
        val handle = intent.getLongExtra("network", -1L)
        fun allowed() = !mesh || LanNetworks.meshNetwork(endpoint)?.networkHandle == handle
        if (mesh) {
            LanNetworks.start(applicationContext)
            if (!allowed()) return finish()
            val manager = getSystemService(ConnectivityManager::class.java) ?: return finish()
            val callback = object : ConnectivityManager.NetworkCallback() {
                private fun checkRoute() {
                    if (!allowed()) runOnUiThread {
                        browser?.stopLoading()
                        finish()
                    }
                }
                override fun onAvailable(network: Network) = checkRoute()
                override fun onLost(network: Network) {
                    if (network.networkHandle == handle) runOnUiThread { finish() }
                }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = checkRoute()
                override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) = checkRoute()
            }
            manager.registerDefaultNetworkCallback(callback)
            releaseMesh = {
                manager.unregisterNetworkCallback(callback)
                SessionCookies.clear(endpoint)
            }
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val frame = FrameLayout(this)
        setContentView(frame)
        ViewCompat.setOnApplyWindowInsetsListener(frame) { v, insets ->
            val pad = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(pad.left, pad.top, pad.right, pad.bottom)
            val visible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (keyboardVisible && !visible) controls?.postMessage(WebMessage("ime-hidden"))
            keyboardVisible = visible
            insets
        }
        frame.doOnAttach {
            WindowCompat.getInsetsController(window, it).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
        onBackPressedDispatcher.addCallback(this) {
            // The page answers with "close" when there is nothing to go back in.
            val port = controls
            if (!phone || port == null) return@addCallback askToLeave(pc.displayName)
            port.postMessage(WebMessage("back"))
            // Nor may a page that has failed trap anybody.
            if (unanswered == null) unanswered = Runnable { unanswered = null; if (!isFinishing) askToLeave(pc.displayName) }
                .also { frame.postDelayed(it, 700) }
        }
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true) // for the tests
        val viewer = WebView(this)
        browser = viewer
        frame.addView(viewer, MATCH_PARENT, MATCH_PARENT)
        locked = state?.getBoolean("locked") ?: settings.lockOnConnect
        addRotationHandle(frame)
        applyRotation()
        viewer.setBackgroundColor(android.graphics.Color.BLACK)
        viewer.keepScreenOn = settings.keepScreenOn
        viewer.isFocusable = true
        viewer.isFocusableInTouchMode = true
        viewer.requestFocus()
        viewer.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN && !view.hasFocus()) view.requestFocus()
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                lastTouch = SystemClock.uptimeMillis()
                val density = resources.displayMetrics.density
                val landscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
                val edgeTap = if (landscape)
                    event.x >= view.width - 40 * density && kotlin.math.abs(event.y - view.height / 2) < 46 * density
                else event.y <= 40 * density && kotlin.math.abs(event.x - view.width / 2) < 46 * density
                if (edgeTap) showRotation()
            }
            false
        }
        viewer.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = false
            userAgentString += " LanRemoteAndroid/" + BuildConfig.VERSION_NAME
        }
        viewer.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                controls?.close()
                controls = null
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (!endpoint.matches(Uri.parse(url)) || isDestroyed || failed) return
                controls?.close()
                val channel = view.createWebMessageChannel()
                controls = channel[0]
                channel[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                    override fun onMessage(port: WebMessagePort, message: WebMessage) {
                        if (phone) when {
                            message.data == "close" -> return finish()
                            message.data == "back-ok" -> { unanswered?.let(frame::removeCallbacks); unanswered = null; return }
                            message.data == "orient free" -> { requestedOrientation = settings.orientation; return }
                            message.data == "orient landscape" -> { requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE; return }
                            message.data == "orient portrait" -> { requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT; return }
                            message.data?.startsWith("shot ") == true -> return save(message.data, pc.displayName, port)
                        }
                        if (message.data != "show-ime" || !view.hasWindowFocus() ||
                            SystemClock.uptimeMillis() - lastTouch > 2000) return
                        view.requestFocus()
                        // A remote focus check finishes after the gesture. Some WebViews
                        // focus the textarea without bringing up the keyboard in this case.
                        view.postDelayed({
                            if (channel[0] === controls && view.hasFocus() && !keyboardVisible) {
                                // Chromium can serve the IME from a proxy view. Request it
                                // for the whole window, not the outer WebView instance.
                                WindowCompat.getInsetsController(window, view).show(WindowInsetsCompat.Type.ime())
                            }
                        }, 100)
                    }
                })
                view.postWebMessage(WebMessage("LanRemoteControls", arrayOf(channel[1])), Uri.parse(endpoint.origin))
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                !endpoint.matches(request.url)

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (!allowed() || !endpoint.matches(request.url))
                    return WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), null)
                return null
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame || failed || isFinishing || isDestroyed) return
                failed = true
                MaterialAlertDialogBuilder(this@ViewerActivity).setTitle("Connection lost")
                    .setMessage(if (phone) "Check that hosting is on on the other phone and that both are on the same network."
                        else if (mesh) "Check Cloudflare One and Mesh access on the PC." else "Check Wi-Fi and make sure the PC is running LanRemote.")
                    .setCancelable(false).setNegativeButton("Leave") { _, _ -> finish() }
                    .setPositiveButton("Retry") { _, _ ->
                        failed = false
                        view.loadUrl(endpoint.baseUrl)
                    }.show()
            }
        }
        viewer.loadUrl(endpoint.baseUrl)
    }

    private fun askToLeave(name: String) {
        MaterialAlertDialogBuilder(this).setTitle("Leave $name?")
            .setMessage("The remote session will close.").setNegativeButton("Stay", null)
            .apply { if (!phone) setNeutralButton(R.string.orientation_controls) { _, _ -> rotationMenu() } }
            .setPositiveButton("Disconnect") { _, _ -> finish() }.show()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        lastInput = SystemClock.uptimeMillis()
    }

    /** Puts a screenshot of the other phone next to this phone's own pictures. */
    private fun save(message: String, name: String, port: WebMessagePort) {
        // The other device wrote the page. It gets one picture at a time, and only for a touch or key.
        if (saving || message.length > 40_000_000 || !hasWindowFocus() || SystemClock.uptimeMillis() - lastInput > 5000) return
        saving = true
        lifecycleScope.launch {
            val done = withContext(Dispatchers.IO) {
                runCatching {
                    check(Build.VERSION.SDK_INT >= 29)
                    val bytes = Base64.decode(message.substringAfter("base64,"), Base64.DEFAULT)
                    val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
                    check(size.outMimeType == "image/png")
                    val time = SimpleDateFormat("yyyy-MM-dd HHmmss", Locale.ROOT).format(Date())
                    val entry = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, name.filter { it.isLetterOrDigit() || it in " -_" }.trim().ifEmpty { "Phone" } + " $time.png")
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/LanRemote")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val uri = checkNotNull(contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, entry))
                    runCatching {
                        checkNotNull(contentResolver.openOutputStream(uri)).use { it.write(bytes) }
                        contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
                    }.onFailure { contentResolver.delete(uri, null, null) }.getOrThrow()
                }.isSuccess
            }
            saving = false
            if (port === controls) port.postMessage(WebMessage(if (done) "saved" else "not-saved"))
        }
    }

    override fun onDestroy() {
        if (::rotation.isInitialized) rotation.removeCallbacks(hideRotation)
        controls?.close()
        controls = null
        browser?.apply {
            stopLoading()
            (parent as? FrameLayout)?.removeView(this)
            destroy()
        }
        browser = null
        releaseMesh?.invoke()
        super.onDestroy()
    }
}
