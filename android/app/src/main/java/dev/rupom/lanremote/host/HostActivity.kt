package dev.rupom.lanremote.host

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnAttach
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import dev.rupom.lanremote.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

/** Turns hosting on and off, and shows how to reach this phone. */
class HostActivity : AppCompatActivity() {
    private val config by lazy { HostConfig.get(this) }
    private lateinit var page: LinearLayout
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { turnOn() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val scroll = ScrollView(this)
        page = column(20)
        scroll.addView(page)
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val margin = ((resources.displayMetrics.widthPixels - dp(640)) / 2).coerceAtLeast(0)
            v.setPadding(bars.left + margin, bars.top, bars.right + margin, bars.bottom)
            insets
        }
        setContentView(scroll)
        val light = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_NO
        scroll.doOnAttach {
            WindowCompat.getInsetsController(window, it).apply { isAppearanceLightStatusBars = light; isAppearanceLightNavigationBars = light }
        }
        lifecycleScope.launch {
            combine(HostService.status, Direct.state, HostService.changed) { status, _, _ -> status }.collect(::show)
        }
    }
    override fun onResume() {
        super.onResume()
        show(HostService.status.value)
        // Catches what Android does not announce, such as the address of the phone's own hotspot.
        if (HostService.status.value.running) HostService.start(this) else HostService.resume(this)
        lifecycleScope.launch(Dispatchers.IO) { if (Direct.pilot == null) Direct.start(this@HostActivity) else if (!Direct.injects) Direct.refresh() }
    }

    private fun show(status: HostService.Status) {
        val y = (page.parent as View).scrollY
        page.removeAllViews()
        page.addView(line("Control this phone", 30, true).apply { letterSpacing = -0.035f })
        page.addView(line("Open a page on your computer, enter a password and use this phone from there."))
        gap(14)
        // The status can lag a switch by a moment. An address whose switch is off is not shown.
        val addresses = status.addresses.filter { if (it.mesh) config.mesh else config.lan }
        card {
            row {
                stretch(column().apply {
                    addView(line(if (status.running) "On" else "Off", 20, true))
                    addView(line(when {
                        status.viewer != null -> "In use by ${status.viewer}"
                        !status.running -> "Nobody can connect"
                        else -> when (HostConfig.Reach.of(config.lan, config.mesh, addresses.any { !it.mesh }, addresses.any { it.mesh })) {
                            HostConfig.Reach.NOBODY -> "Nobody can connect. Turn on network or Mesh access below."
                            HostConfig.Reach.NETWORK -> "Ready on your network"
                            HostConfig.Reach.MESH -> "Ready over Mesh"
                            HostConfig.Reach.WAITING_FOR_NETWORK -> "Waiting for Wi-Fi"
                            HostConfig.Reach.WAITING_FOR_MESH -> "Waiting for Mesh"
                        }
                    }, 14))
                })
                addView(MaterialSwitch(context).apply {
                    contentDescription = "Let my computers control this phone"
                    isChecked = status.running
                    filterTouchesWhenObscured = true
                    setOnClickListener { if (isChecked) { isChecked = false; askToTurnOn() } else turnOff() }
                })
            }
            for (address in addresses) addView(line(address.url, 19, true).apply {
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
                setPadding(0, dp(12), 0, dp(2))
            })
            if (addresses.any { !it.mesh }) addView(line("Type this address in a browser on the same Wi-Fi, and bookmark it.", 13))
            if (addresses.any { it.mesh }) addView(line("The address that starts with 100 works anywhere through your Cloudflare Mesh.", 13))
            if (status.viewer != null) addView(button("End session", false) { HostService.start(this@HostActivity, HostService.KICK) })
        }
        val paused = config.enabled && !StayAwake.exempt(this)
        val stopped = config.enabled && config.startOnBoot && StayAwake.autostart(this) == false
        if (paused || stopped) {
            section("Keep it reachable")
            card {
                if (paused) option("Battery", if (StayAwake.xiaomi) "This phone pauses LanRemote when the screen is off. Choose No restrictions."
                    else "Android may pause LanRemote when the screen is off.", "Allow") { StayAwake.askExemption(this@HostActivity) }
                if (stopped) option("Autostart", "Off, so hosting does not come back after a restart. Turn it on for LanRemote.", "Open") { StayAwake.openAutostart(this@HostActivity) }
            }
        }
        status.problem?.let { problem -> card { addView(line(problem, 15, true)) } }

        section("Sign-in")
        card {
            option("Password", if (config.password == null) "Choose one to start" else "Set", "Change") { askPassword() }
            for (device in config.devices.asReversed()) option(device.name,
                "Stays signed in since " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(device.since)), "Remove") {
                config.forget(device.id)
                HostService.changed.value++
            }
        }

        section("How it works")
        card { direct(status) }

        section("Access")
        card {
            toggle("Available on your network", if (config.lan) "Computers on the same Wi-Fi, Ethernet, hotspot or USB connection can connect."
                else "Off. Only Cloudflare Mesh can be used, if it is on.", config.lan) { config.lan = it; settingsChanged() }
            val connected = addresses.any { it.mesh }
            toggle("Available over Mesh", when {
                !config.mesh -> "Use this phone away from home, through your own Cloudflare Mesh."
                !status.running -> "Turn hosting on to see the address."
                connected -> "Connected. Your other Mesh devices can open the address above."
                else -> "Not connected. Open Cloudflare One on this phone and connect."
            }, config.mesh) { config.mesh = it; settingsChanged() }
            if (config.mesh && status.running && !connected) addView(button("Open Cloudflare One", false) { openCloudflare() })
        }

        section("Encryption")
        card { encryption() }

        section("Options")
        card {
            toggle("Allow control", "Turn off to let computers only watch.", config.allowControl) {
                config.allowControl = it
                Controls.allowed = it && HostService.status.value.viewer != null
                if (!it) Controls.release()
                HostService.optionsChanged.value++ // the sound goes back to the phone for a viewer that may only watch
            }
            toggle("Keep the phone awake", "While a computer is connected, the screen does not turn off by itself.", config.stayAwake) {
                config.stayAwake = it
                HostService.optionsChanged.value++
            }
            toggle("Start with the phone", "Hosting comes back after a restart, once you unlock the phone.", config.startOnBoot) { config.startOnBoot = it }
        }
        page.addView(button("Back to computers", false) { finish() })
        page.post { (page.parent as? View)?.scrollTo(0, y) }
    }

    private fun LinearLayout.direct(status: HostService.Status) {
        when (Direct.state.value) {
            Direct.State.READY -> addView(line("Direct control is on", 16, true)).also {
                addView(line(if (Direct.canStartItself(context)) "No casting prompt, and it works on the lock screen."
                    else "No casting prompt. After a restart, run the setup on your computer again, or finish the step below.", 14))
            }
            Direct.State.VIEW -> {
                addView(line("Direct control can show the screen", 16, true))
                addView(line("This phone blocks remote touch. On Xiaomi, also turn on USB debugging (Security settings) in Developer options. Until then Accessibility is used for touch.", 14))
            }
            Direct.State.OFF -> {
                addView(line("Screen casting", 16, true))
                addView(line("Android asks once when hosting starts, and shows a casting icon. Direct control removes both and works on the lock screen.", 14))
                if (status.running && status.needsConsent) addView(button("Allow casting now", true) { openConsent() })
            }
        }
        if (Direct.state.value != Direct.State.OFF && Build.VERSION.SDK_INT >= 30 && !Direct.canStartItself(context)) {
            addView(button("Start by itself after a restart", false) { authorize() })
        }
        if (Direct.state.value == Direct.State.OFF) addView(button("Set up direct control", false) { explainDirect() })
        if (config.adbTrusted) option("Starts by itself after a restart", if (Direct.debugging(context)) "Keep USB debugging on in Developer options"
            else "USB debugging is off. Turn it on in Developer options.", "Turn off") {
            Direct.stopStartingItself(context)
            HostService.changed.value++
        }
        if (!Direct.injects) option("Accessibility touch", if (GestureService.available) "On" else "Needed for touch without direct control",
            if (GestureService.available) "Settings" else "Turn on") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
    }
    private fun settingsChanged() {
        if (HostService.status.value.running) HostService.start(this, HostService.CHANGED)
        HostService.changed.value++
    }
    private fun openCloudflare() {
        val app = "com.cloudflare.cloudflareoneagent"
        startActivity(packageManager.getLaunchIntentForPackage(app)
            ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$app")))
    }

    private fun LinearLayout.encryption() {
        if (config.lan) toggle("HTTPS on your local network", "Protects the page itself, so nobody on the network can change it.", config.lanHttps) { on ->
            encrypt(on) { config.lanHttps = on }
        }
        if (config.mesh) toggle("HTTPS over Mesh", "Mesh is already encrypted by Cloudflare. This adds protection up to the phone.", config.meshHttps) { on ->
            encrypt(on) { config.meshHttps = on }
        }
        if (!(config.lan && config.lanHttps) && !(config.mesh && config.meshHttps)) return addView(line("Video, touch and typing are always encrypted, and the password is never sent.", 13))
        val print = config.authority?.let { runCatching { Certificates.fingerprint(Certificates.read(android.util.Base64.decode(it, 0))) }.getOrNull() } ?: return
        addView(line("Each computer has to trust this phone's certificate once. Open the address there and follow the steps. The fingerprint must be:", 14))
        addView(line(print, 13, true).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true) })
        option("Certificate", "Send it to a computer", "Share") { shareCertificate() }
        option("New certificate", "Every computer has to trust it again", "Replace") {
            MaterialAlertDialogBuilder(context).setTitle("Replace the certificate?")
                .setMessage("Computers that trust the current one show a warning until they trust the new one. Remove the old one there.")
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton("Replace") { _, _ -> encrypt(true, replace = true) {} }.show()
        }
    }
    private fun encrypt(on: Boolean, replace: Boolean = false, apply: () -> Unit) {
        lifecycleScope.launch {
            val ready = !on || withContext(Dispatchers.IO) {
                runCatching { HostTls.get(this@HostActivity).run { if (replace) replace() else authority() } }.isSuccess
            }
            if (ready) apply() else toast("This phone could not create a certificate.")
            settingsChanged()
        }
    }
    private fun shareCertificate() {
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) {
                File(cacheDir, "certificate").apply { mkdirs() }.resolve("lanremote-ca.crt").apply { writeBytes(HostTls.get(this@HostActivity).authority().encoded) }
            }
            val uri = FileProvider.getUriForFile(this@HostActivity, "$packageName.updates", file)
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/x-x509-ca-cert").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Send the certificate"))
        }
    }
    private fun openConsent() { startActivity(Intent(this, ConsentActivity::class.java)) }

    private fun explainDirect() {
        MaterialAlertDialogBuilder(this).setTitle("Set up direct control").setMessage(
            "1. In Android settings, open About phone and tap Build number seven times.\n\n" +
            "2. In Developer options, turn on USB debugging. On Xiaomi also turn on USB debugging (Security settings).\n\n" +
            "3. Connect the phone to your computer with a USB cable and accept the debugging question.\n\n" +
            "4. On the computer, run the LanRemote phone setup (phone-setup.ps1). You need it only once.\n\n" +
            "Keep USB debugging on afterwards. The helper runs with Android's debugging permissions and answers only to LanRemote.")
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton("Developer options") { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                    .onFailure { startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)) }
            }.show()
    }
    private fun authorize() {
        lifecycleScope.launch {
            // The first time this creates the key, which takes a moment.
            val fingerprint = withContext(Dispatchers.IO) { runCatching { Adb.fingerprint() }.getOrNull() } ?: return@launch toast("This phone cannot store a debugging key.")
            MaterialAlertDialogBuilder(this@HostActivity).setTitle("Start by itself after a restart").setMessage(
                "Do this at home, on your own Wi-Fi, while the phone setup on your computer waits.\n\n" +
                "LanRemote gets its own debugging key, so it can start direct control without a cable. Android asks up to two questions about it. " +
                "Tick Always allow and tap Allow, but only if the first one shows this fingerprint:\n\n$fingerprint\n\n" +
                "Android normally forgets debugging approvals after seven days. This turns that off for every computer you have approved. You can turn it back on here.")
                .setNegativeButton(R.string.action_cancel, null).setPositiveButton("Continue") { _, _ -> waitForApproval(fingerprint) }.show()
        }
    }
    private fun waitForApproval(fingerprint: String) {
        val waiting = MaterialAlertDialogBuilder(this).setTitle("Answer Android's questions")
            .setMessage("Tick Always allow and tap Allow. The fingerprint must be:\n\n$fingerprint\n\nCancel any other question. If none appears, check that the phone setup on your computer is waiting.")
            .setNegativeButton(R.string.action_cancel, null).show()
        lifecycleScope.launch {
            val ok = Direct.authorize(this@HostActivity)
            if (waiting.isShowing) waiting.dismiss()
            toast(if (ok) "Done. You can finish the setup on your computer." else "Not finished. Run the setup on your computer and try again.")
            show(HostService.status.value)
        }
    }

    private fun askToTurnOn() {
        if (config.password == null) return askPassword { askToTurnOn() }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            return notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        turnOn()
    }
    private fun turnOn() {
        config.enabled = true
        HostService.start(this)
        lifecycleScope.launch {
            // Without the helper, settle Android's casting question now instead of when a computer connects.
            if (!Direct.start(this@HostActivity) && Direct.pilot == null) openConsent()
        }
    }
    private fun turnOff() {
        config.enabled = false
        HostService.start(this, HostService.OFF)
    }

    private fun askPassword(then: () -> Unit = {}) {
        fun field(hint: String) = TextInputLayout(this).apply {
            this.hint = hint
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            addView(TextInputEditText(context).apply {
                setSingleLine()
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                typeface = Typeface.DEFAULT // a password field switches its label to monospace
            })
            setPadding(0, dp(6), 0, dp(6))
        }
        val first = field("New password")
        val second = field("Repeat password")
        val form = column(22).apply {
            addView(line("Whoever knows it can use this phone from your network. Choose a long one that you use nowhere else, and not your screen lock. Changing it signs out every computer.", 14))
            addView(first)
            addView(second)
        }
        val dialog = MaterialAlertDialogBuilder(this).setTitle("Password for this phone").setView(ScrollView(this).apply { addView(form) })
            .setNegativeButton(R.string.action_cancel, null).setPositiveButton(R.string.action_save, null).show()
        val save = dialog.getButton(-1)
        save.setOnClickListener {
            val value = first.editText!!.text.toString()
            first.error = if (HostConfig.tooWeak(value)) "Use at least ${HostConfig.MIN_PASSWORD} characters, not only digits" else null
            second.error = if (value != second.editText!!.text.toString()) "The two passwords don't match" else null
            if (first.error != null || second.error != null) return@setOnClickListener
            save.isEnabled = false
            lifecycleScope.launch {
                withContext(Dispatchers.Default) { config.setPassword(value) }
                if (HostService.status.value.viewer != null) HostService.start(this@HostActivity, HostService.KICK)
                if (dialog.isShowing) dialog.dismiss()
                HostService.changed.value++
                then()
            }
        }
    }

    // Small view helpers in the style of the home screen.
    private fun dp(v: Int) = (resources.displayMetrics.density * v).toInt()
    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    private fun column(padding: Int = 0) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        dp(padding).let { setPadding(it, it, it, it) }
    }
    private fun line(value: String, size: Int = 15, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
        setTextColor(getColor(if (bold) R.color.md_on_surface else R.color.md_on_surface_variant))
        setPadding(0, dp(3), 0, dp(3))
    }
    private fun gap(height: Int) = page.addView(Space(this), 1, dp(height))
    private fun section(title: String) {
        gap(10)
        page.addView(line(title, 16, true))
        gap(6)
    }
    private fun card(fill: LinearLayout.() -> Unit) {
        page.addView(MaterialCardView(this).apply {
            radius = dp(18).toFloat()
            strokeWidth = 1
            strokeColor = getColor(R.color.md_outline_variant)
            cardElevation = 0f
            setCardBackgroundColor(getColor(R.color.md_surface))
            addView(column(16).apply(fill))
        })
        gap(12)
    }
    private fun LinearLayout.row(fill: LinearLayout.() -> Unit) {
        addView(LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(52); fill() }, -1, -2)
    }
    private fun LinearLayout.stretch(view: View) = addView(view, LinearLayout.LayoutParams(0, -2, 1f))
    private fun LinearLayout.option(title: String, detail: String, action: String, click: () -> Unit) = row {
        stretch(column().apply { setPadding(0, 0, dp(12), 0); addView(line(title, 16, true)); addView(line(detail, 14)) })
        addView(MaterialButton(context, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            text = action
            isAllCaps = false
            minHeight = dp(48)
            filterTouchesWhenObscured = true
            contentDescription = "$action $title"
            setOnClickListener { click() }
        })
    }
    private fun LinearLayout.toggle(title: String, detail: String, on: Boolean, change: (Boolean) -> Unit) = row {
        val switch = MaterialSwitch(context).apply {
            contentDescription = title
            isChecked = on
            filterTouchesWhenObscured = true
            setOnCheckedChangeListener { _, checked -> change(checked) }
        }
        stretch(column().apply {
            setPadding(0, 0, dp(12), 0)
            addView(line(title, 16, true))
            addView(line(detail, 14))
            filterTouchesWhenObscured = true
            setOnClickListener { switch.toggle() }
        })
        addView(switch)
    }
    private fun button(title: String, strong: Boolean, click: () -> Unit) =
        (if (strong) MaterialButton(this) else MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)).apply {
            text = title
            isAllCaps = false
            minHeight = dp(52)
            cornerRadius = dp(12)
            filterTouchesWhenObscured = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
            setOnClickListener { click() }
        }
}
