package dev.rupom.lanremote

import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetBehavior
import android.os.Bundle
import android.text.InputType
import android.view.*
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.*
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.*
import dev.rupom.lanremote.data.*
import dev.rupom.lanremote.net.*
import kotlinx.coroutines.*

class MainActivity : AppCompatActivity() {
    private val updates by lazy { Updates(this) }
    private val store by lazy { ComputerStore.get(this) }
    private val secrets by lazy { SecretStore.get(this) }
    private val settings by lazy { AppSettings.get(this) }
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val port get() = prefs.getInt("port", Computer.DEFAULT_PORT)
    private lateinit var saved: LinearLayout
    private lateinit var nearby: LinearLayout
    private var scan: Job? = null
    private var connection: Job? = null

    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
    private fun column(padding: Int = 0) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(padding), dp(padding), dp(padding), dp(padding))
    }
    private fun label(value: String, size: Int = 15, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
        setTextColor(getColor(if (bold) R.color.md_on_surface else R.color.md_on_surface_variant))
        setPadding(0, dp(3), 0, dp(3))
    }
    private fun action(title: String, click: () -> Unit) = MaterialButton(this).apply {
        text = title
        isAllCaps = false
        cornerRadius = dp(12)
        minHeight = dp(56)
        elevation = 0f
        setOnClickListener { click() }
    }
    private fun icon(id: Int, description: String, click: () -> Unit) = ImageButton(this).apply {
        contentDescription = description
        setImageResource(id)
        setColorFilter(getColor(R.color.md_on_surface))
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        val attr = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, attr, true)
        setBackgroundResource(attr.resourceId)
        setOnClickListener { click() }
    }
    private fun LinearLayout.gap(height: Int) = addView(Space(context), 1, dp(height))
    private fun surface() = MaterialCardView(this).apply {
        radius = dp(18).toFloat()
        strokeWidth = 1
        strokeColor = getColor(R.color.md_outline_variant)
        cardElevation = 0f
        setCardBackgroundColor(getColor(R.color.md_surface))
    }
    private fun section(title: String) = label(title, 16, true)
    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun LinearLayout.stretch(view: View) = addView(view, LinearLayout.LayoutParams(0, -2, 1f))
    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    private fun dialog() = MaterialAlertDialogBuilder(this)
    private fun field(hint: String, value: String = "") = TextInputLayout(this).apply {
        this.hint = hint
        boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
        val radius = dp(12).toFloat()
        setBoxCornerRadii(radius, radius, radius, radius)
        addView(TextInputEditText(context).apply { setSingleLine(); setText(value) })
        setPadding(0, dp(6), 0, dp(6))
    }
    private fun TextInputLayout.value() = editText!!.text.toString()

    override fun onCreate(state: Bundle?) {
        settings.applyTheme()
        super.onCreate(state)
        LanNetworks.start(applicationContext)
        updates.schedule()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = ScrollView(this)
        val light = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_NO
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val pad = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val margin = ((view.resources.displayMetrics.widthPixels - dp(980)) / 2).coerceAtLeast(0)
            view.setPadding(pad.left + margin, pad.top, pad.right + margin, pad.bottom)
            insets
        }
        val page = column(20)
        root.addView(page)
        page.addView(row().apply {
            val mark = ImageView(context).apply {
                setImageResource(R.drawable.ic_link_pc)
                setColorFilter(getColor(R.color.md_primary))
            }
            addView(mark, dp(28), dp(28))
            addView(Space(context), dp(8), 1)
            stretch(label(getString(R.string.app_name), 19, true))
            addView(icon(R.drawable.ic_preferences, getString(R.string.settings_title)) { preferences() })
        })
        page.gap(20)
        page.addView(row().apply {
            stretch(label("Computers", 30, true).apply { letterSpacing = -0.035f })
            addView(icon(R.drawable.ic_reload, "Refresh computers") { refresh(true) })
        })
        page.gap(14)
        val wide = resources.configuration.screenWidthDp >= 700
        val lists = if (wide) row().apply { gravity = Gravity.TOP } else column()
        page.addView(lists)
        val library = column()
        val network = column()
        if (wide) {
            lists.stretch(library)
            lists.addView(Space(this), dp(24), 1)
            lists.stretch(network)
        } else {
            lists.addView(library)
            lists.addView(network)
        }
        saved = column()
        library.addView(saved)
        library.addView(action("Add computer") { edit(null) }.apply {
            setIconResource(R.drawable.ic_plus)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
        }, -1, -2)
        if (!wide) network.gap(24)
        network.addView(section("Nearby computers"))
        network.gap(8)
        nearby = column()
        network.addView(nearby)
        setContentView(root)
        // Some Android builds have no DecorView until the content is attached.
        root.doOnAttach {
            WindowCompat.getInsetsController(window, it).apply {
                isAppearanceLightStatusBars = light
                isAppearanceLightNavigationBars = light
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (requestedOrientation != settings.orientation) requestedOrientation = settings.orientation
        refresh(settings.autoDiscover)
    }

    private fun card(parent: LinearLayout, pc: Computer, known: Boolean): TextView {
        val status = label(getString(if (known) R.string.status_checking else R.string.status_online), 13)
        if (!known) status.setTextColor(getColor(R.color.status_online))
        val item = surface()
        val body = column(16)
        val heading = row()
        val visual = ImageView(this).apply {
            setImageResource(R.drawable.ic_computer)
            setColorFilter(getColor(R.color.md_primary))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(getColor(R.color.md_primary_container))
            }
        }
        heading.addView(visual, dp(44), dp(44))
        heading.addView(Space(this), dp(12), 1)
        heading.stretch(column().apply {
            addView(label(pc.displayName, 18, true).apply {
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            addView(label(pc.endpoint.display, 13).apply { typeface = Typeface.MONOSPACE })
        })
        if (known) heading.addView(icon(R.drawable.ic_more,
            getString(R.string.cd_more_options, pc.displayName)) { options(pc) })
        body.addView(heading)
        body.gap(14)
        body.addView(View(this).apply { setBackgroundColor(getColor(R.color.md_outline_variant)) }, -1, 1)
        body.gap(6)
        body.addView(row().apply {
            stretch(status)
            addView(MaterialButton(context, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
                text = getString(R.string.action_connect)
                setIconResource(R.drawable.ic_next)
                iconGravity = MaterialButton.ICON_GRAVITY_TEXT_END
                minHeight = dp(48)
                isAllCaps = false
                setOnClickListener { connect(pc) }
            })
        })
        pc.mesh?.takeUnless { it == pc.endpoint }?.let { remote ->
            body.addView(row().apply {
                stretch(label(remote.display, 13).apply { typeface = Typeface.MONOSPACE })
                addView(MaterialButton(context, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
                    text = "Via Mesh"
                    minHeight = dp(48)
                    isAllCaps = false
                    setOnClickListener { connectMesh(pc, remote) }
                })
            })
        }
        item.addView(body)
        parent.addView(item)
        parent.gap(12)
        return status
    }

    private fun emptyLibrary() {
        val body = column(20).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(ImageView(context).apply { setImageResource(R.drawable.desk) }, dp(188), dp(108))
            gap(12)
            addView(label("Connect your first PC", 20, true).apply { gravity = Gravity.CENTER })
            addView(label("Enter the address from LanRemote on your PC or choose a nearby computer.", 14).apply {
                gravity = Gravity.CENTER
                maxWidth = dp(310)
                setLineSpacing(dp(3).toFloat(), 1f)
            })
        }
        saved.addView(surface().apply { addView(body) })
        saved.gap(10)
    }

    private fun refresh(discover: Boolean) {
        scan?.cancel()
        saved.removeAllViews()
        nearby.removeAllViews()
        val computers = store.computers.value.sortedByDescending { it.lastConnected }
        if (computers.isEmpty()) emptyLibrary()
        scan = lifecycleScope.launch {
            for (pc in computers) {
                val status = card(saved, pc, true)
                launch {
                    if (pc.endpoint.isMesh()) {
                        status.text = if (LanNetworks.meshNetwork(pc.endpoint) != null) "Via Mesh" else "Connect Cloudflare One"
                        return@launch
                    }
                    val online = HostApi.hello(pc.endpoint, 1800) is HelloResult.Ok
                    status.text = if (online) getString(R.string.status_online) else getString(R.string.status_offline)
                    if (online) status.setTextColor(getColor(R.color.status_online))
                }
            }
            val message = label(if (discover) "Looking for PCs…" else "Tap Refresh to search this network.")
            val hint = row().apply {
                addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_network)
                    setColorFilter(getColor(R.color.md_on_surface_variant))
                }, dp(22), dp(22))
                addView(Space(context), dp(12), 1)
                stretch(message)
            }
            nearby.addView(hint)
            if (discover) {
                Discovery.discover(applicationContext).collect { host ->
                    if (host.endpoint.isLocal() && store.find(host.host, host.port) == null) {
                        nearby.removeView(hint)
                        card(nearby, Computer(ComputerStore.newId(), host.name, false, host.host,
                            host.port, host.passwordRequired, host.deviceType, 0, emptyList(), https = host.https), false)
                    }
                }
                message.text = getString(R.string.hint_none_found)
            }
        }
    }

    private fun forget(pc: Computer) {
        DeviceIdentity.forget(pc.id)
        secrets.removePassword(pc.id)
        SessionCookies.clear(pc.endpoint)
        pc.mesh?.let(SessionCookies::clear)
    }

    private fun options(pc: Computer) {
        val items = mutableListOf(getString(R.string.menu_edit), "Forget sign-in", getString(R.string.action_remove))
        if (pc.canWake) items.add(getString(R.string.action_wake))
        dialog().setTitle(pc.displayName).setItems(items.toTypedArray()) { _, index ->
            when (items[index]) {
                getString(R.string.menu_edit) -> edit(pc)
                "Forget sign-in" -> { forget(pc); toast("Sign-in forgotten") }
                getString(R.string.action_remove) -> dialog().setTitle("Remove " + pc.displayName + "?")
                    .setNegativeButton(getString(R.string.action_cancel), null).setPositiveButton(getString(R.string.action_remove)) { _, _ ->
                        forget(pc)
                        store.remove(pc.id)
                        refresh(settings.autoDiscover)
                    }.show()
                getString(R.string.action_wake) -> lifecycleScope.launch {
                    toast(if (WakeOnLan.send(applicationContext, pc.wakeTargets)) "Wake request sent" else "Could not send wake request")
                }
            }
        }.show()
    }

    private fun edit(pc: Computer?) {
        val name = field("Name (optional)", pc?.name.orEmpty())
        val address = field("IP or full HTTPS address", pc?.endpoint?.display.orEmpty())
        val mesh = field("Alternate Mesh IP (optional)", pc?.mesh?.takeUnless { it == pc.endpoint }?.display.orEmpty())
        val form = column(20).apply {
            addView(address)
            address.helperText = "Example: 192.168.1.42:" + port
            gap(8)
            addView(name)
            gap(12)
            addView(mesh)
            mesh.helperText = "Enter the Mesh address above for remote-only access, or here as a second route to a local PC."
        }
        val prompt = dialog().setTitle(if (pc == null) getString(R.string.sheet_add_title) else getString(R.string.sheet_edit_title))
            .setView(ScrollView(this).apply { addView(form) }).setNegativeButton(getString(R.string.action_cancel), null)
            .setPositiveButton(getString(R.string.action_save), null).show()
        prompt.getButton(-1).setOnClickListener {
            val ep = Endpoint.parse(address.value().ifBlank { mesh.value() }, port)
            if (ep == null || (!ep.isLocal() && !ep.isMesh())) {
                address.error = "Enter a LAN or Mesh IPv4 address and valid port"
                return@setOnClickListener
            }
            val alternate = Endpoint.parse(mesh.value(), ep.port)
            if (ep.isMesh() && mesh.value().isNotBlank() && alternate != ep) {
                mesh.error = "Use the second field only with a local address"
                return@setOnClickListener
            }
            val remote = if (ep.isMesh()) ep else alternate
            if (mesh.value().isNotBlank() && remote?.isMesh() != true) {
                mesh.error = "Use a Mesh IP from 100.96.x.x to 100.111.x.x"
                return@setOnClickListener
            }
            val existing = store.find(ep.host, ep.port)
            if (existing != null && existing.id != pc?.id) {
                address.error = "This PC is already saved"
                return@setOnClickListener
            }
            val title = name.value().trim()
            if (pc != null && ep != pc.endpoint) forget(pc)
            val base = pc?.takeIf { ep == it.endpoint } ?: Computer(pc?.id ?: ComputerStore.newId(),
                "", false, ep.host, ep.port, true, null, 0, emptyList())
            if (pc?.mesh != remote) pc?.mesh?.let(SessionCookies::clear)
            store.upsert(base.copy(name = title, customName = title.isNotEmpty(), mesh = remote, https = ep.https))
            prompt.dismiss()
            refresh(settings.autoDiscover)
        }
    }

    private fun connectMesh(pc: Computer, remote: Endpoint) {
        if (connection?.isActive == true) return
        val network = LanNetworks.meshNetwork(remote)
            ?: return toast("Connect Cloudflare One with a Mesh IP first.")
        connection = lifecycleScope.launch {
            val login = HostApi.trust(remote, pc.id, false)
            if (login == null) {
                val info = (HostApi.hello(remote, 4500) as? HelloResult.Ok)?.info
                    ?: return@launch toast(if (remote.https) "Check Mesh, the HTTPS address and the PC certificate." else "Check Cloudflare One, the address and Mesh access on the PC.")
                if (LanNetworks.meshNetwork(remote) != network) return@launch toast("Mesh network changed. Reconnect.")
                if (info.meshPassword) return@launch signIn(pc, info, remote, network)
                dialog().setTitle("Connect over Mesh")
                    .setMessage("Ask the host to enable password sign-in or start pairing. On Windows, open Cloudflare Mesh and choose Pair device.")
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton("Pair with PC") { _, _ -> pairMesh(pc, remote) }.show()
                return@launch
            }
            if (LanNetworks.meshNetwork(remote) != network) return@launch toast("Mesh network changed. Reconnect.")
            SessionCookies.install(remote, login.cookies)
            startActivity(Intent(this@MainActivity, ViewerActivity::class.java)
                .putExtra("id", pc.id).putExtra("mesh", true).putExtra("network", network.networkHandle))
        }
    }

    private fun pairMesh(pc: Computer, remote: Endpoint) {
        connection = lifecycleScope.launch {
            val result = HostApi.trust(remote, pc.id, true)
                ?: return@launch toast("Check Mesh access and open Pair device on the PC first.")
            dialog().setTitle(result.code)
                .setMessage("Compare this code with the one on the PC. Approve only if they match, then tap Connect.")
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_connect) { _, _ -> connectMesh(pc, remote) }.show()
        }
    }

    private fun connect(pc: Computer) {
        if (pc.endpoint.isMesh()) return connectMesh(pc, pc.endpoint)
        if (connection?.isActive == true) return
        val ep = pc.endpoint
        if (!ep.isLocal()) return toast("Use a private IPv4 address")
        connection = lifecycleScope.launch {
            val info = (HostApi.hello(ep, 3500, SessionCookies.header(ep)) as? HelloResult.Ok)?.info
                ?: return@launch toast(if (ep.https) "Check the HTTPS address and the PC certificate in Android settings." else "Cannot reach LanRemote. Check the IP, port and Wi-Fi.")
            when {
                !info.passwordRequired -> open(pc, info)
                info.deviceTrust && trusted(pc) -> open(pc, info)
                !info.deviceTrust && info.authenticated -> open(pc, info)
                !info.passwordSet -> toast("Set a password in LanRemote on the PC first.")
                else -> signIn(pc, info)
            }
        }
    }

    private suspend fun trusted(pc: Computer): Boolean {
        val login = HostApi.trust(pc.endpoint, pc.id, false) ?: return false
        SessionCookies.install(pc.endpoint, login.cookies)
        return true
    }

    private fun pair(pc: Computer, info: HelloInfo) {
        connection = lifecycleScope.launch {
            val request = HostApi.trust(pc.endpoint, pc.id, true)
            if (request == null) {
                toast("On the PC, open Security and select Add device. Then try again.")
                signIn(pc, info)
                return@launch
            }
            store.upsert(pc)
            dialog().setTitle(request.code)
                .setMessage("Compare this code with the one in Security on your PC. If they match, approve there, then tap Connect.")
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_connect) { _, _ -> connect(pc) }.show()
        }
    }

    private fun signIn(pc: Computer, info: HelloInfo, target: Endpoint = pc.endpoint, vpn: android.net.Network? = null) {
        val password = field("PC password")
        password.editText!!.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        password.endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
        val previous = if (vpn == null) secrets.getPassword(pc.id) else null
        password.editText!!.setText(previous)
        val remember = CheckBox(this).apply { text = getString(R.string.switch_remember); isChecked = previous != null }
        val form = column(20).apply {
            addView(label(target.display))
            addView(password)
            if (vpn == null) addView(remember)
            addView(label(when {
                target.https -> "Connected over HTTPS."
                vpn != null -> "HTTP inside Mesh. Use only on a trusted network."
                else -> "Use only on trusted Wi-Fi. Sign-in uses HTTP."
            }, 13))
        }
        val prompt = dialog().setTitle("Sign in to " + info.name)
            .setView(ScrollView(this).apply { addView(form) }).setNegativeButton(getString(R.string.action_cancel), null)
            .apply {
                if (info.deviceTrust) setNeutralButton("Pair with PC") { _, _ -> if (vpn != null) pairMesh(pc, target) else pair(pc, info) }
            }
            .setPositiveButton(getString(R.string.action_connect), null).show()
        val submit = prompt.getButton(-1)
        submit.setOnClickListener {
            val value = password.value()
            if (value.isEmpty()) {
                password.error = "Enter the PC password"
                return@setOnClickListener
            }
            submit.isEnabled = false
            val save = remember.isChecked
            connection = lifecycleScope.launch {
                if (vpn != null && LanNetworks.meshNetwork(target) != vpn) {
                    prompt.dismiss()
                    return@launch toast("Mesh network changed. Reconnect.")
                }
                val result = HostApi.auth(target, value, save)
                if (!prompt.isShowing) return@launch
                if (result !is AuthResult.Ok) submit.isEnabled = true
                when (result) {
                    is AuthResult.Ok -> {
                        if (vpn != null) {
                            prompt.dismiss()
                            if (LanNetworks.meshNetwork(target) != vpn) return@launch toast("Mesh network changed. Reconnect.")
                            if (result.setCookies.isEmpty()) return@launch toast("The host did not issue a session.")
                            SessionCookies.install(target, result.setCookies)
                            startActivity(Intent(this@MainActivity, ViewerActivity::class.java)
                                .putExtra("id", pc.id).putExtra("mesh", true).putExtra("network", vpn.networkHandle))
                            return@launch
                        }
                        SessionCookies.install(pc.endpoint, result.setCookies)
                        if (!save) secrets.removePassword(pc.id)
                        else if (!secrets.setPassword(pc.id, value)) toast("Could not store password")
                        val updated = HostApi.hello(pc.endpoint, 2500, SessionCookies.header(pc.endpoint))
                        if (prompt.isShowing) {
                            prompt.dismiss()
                            open(pc, (updated as? HelloResult.Ok)?.info ?: info)
                        }
                    }
                    is AuthResult.Rejected -> password.error = when (result.reason) {
                        AuthResult.Reason.WRONG_PASSWORD -> "Incorrect password"
                        AuthResult.Reason.RATE_LIMITED -> "Wait one minute and try again"
                        AuthResult.Reason.PASSWORD_NOT_SET -> "Set a password on the PC first"
                        else -> result.message ?: "Sign-in failed"
                    }
                    AuthResult.Unreachable -> password.error = "PC unavailable. Check Wi-Fi."
                }
            }
        }
    }

    private fun open(pc: Computer, info: HelloInfo) {
        val targets = info.lan.map { WakeTarget(it.mac, it.broadcast) }
        store.upsert(pc.copy(name = if (pc.customName) pc.name else info.name,
            lastConnected = System.currentTimeMillis(), passwordRequired = info.passwordRequired,
            deviceType = info.deviceType, wakeTargets = targets.ifEmpty { pc.wakeTargets }))
        startActivity(Intent(this, ViewerActivity::class.java).putExtra("id", pc.id))
    }

    private fun preferences() {
        val portField = field("Default port", port.toString())
        portField.editText!!.inputType = InputType.TYPE_CLASS_NUMBER
        val theme = Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, listOf("System", getString(R.string.theme_light), getString(R.string.theme_dark)))
            setSelection(settings.themeMode.ordinal)
        }
        val sheet = BottomSheetDialog(this)
        val form = column(22)
        form.addView(label(getString(R.string.settings_title), 25, true))
        form.gap(16)
        fun option(title: Int, enabled: Boolean, hint: Int? = null): MaterialSwitch {
            val control = MaterialSwitch(this).apply {
                contentDescription = getString(title)
                isChecked = enabled
            }
            form.addView(row().apply {
                minimumHeight = dp(58)
                setPadding(0, dp(5), 0, dp(5))
                stretch(column().apply {
                    setPadding(0, 0, dp(10), 0)
                    addView(label(getString(title), 15, true))
                    if (hint != null) addView(label(getString(hint), 13))
                })
                addView(control)
                setOnClickListener { control.toggle() }
            })
            return control
        }
        val rotate = option(R.string.auto_rotate, settings.autoRotate, R.string.rotate_hint)
        val lock = option(R.string.lock_on_connect, settings.lockOnConnect, R.string.lock_hint)
        val awake = option(R.string.setting_keep_screen_on, settings.keepScreenOn)
        val discover = option(R.string.setting_auto_discover, settings.autoDiscover)
        form.addView(row().apply {
            stretch(label(getString(R.string.setting_theme), 15, true))
            addView(theme, dp(145), dp(54))
        })
        form.addView(portField)
        form.gap(12)
        form.addView(action(getString(R.string.action_save)) {
            val number = portField.value().toIntOrNull()
            if (number == null || !isLanPort(number)) {
                portField.error = "Use 1024–65535 except 17591 and 47575"
                return@action
            }
            prefs.edit().putInt("port", number).apply()
            settings.autoDiscover = discover.isChecked
            settings.keepScreenOn = awake.isChecked
            settings.autoRotate = rotate.isChecked
            settings.lockOnConnect = lock.isChecked
            settings.themeMode = AppSettings.ThemeMode.entries[theme.selectedItemPosition]
            sheet.dismiss()
            refresh(settings.autoDiscover)
            requestedOrientation = settings.orientation
            settings.applyTheme()
        }, -1, -2)
        form.addView(MaterialButton(this, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            text = "Forget all sign-ins"
            setTextColor(getColor(R.color.md_error))
            isAllCaps = false
            setOnClickListener {
                dialog().setTitle("Forget all saved sign-ins?").setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton("Forget") { _, _ -> store.computers.value.forEach(::forget) }.show()
            }
        })
        form.addView(MaterialButton(this, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            text = "About LanRemote  ·  " + BuildConfig.VERSION_NAME
            isAllCaps = false
            setOnClickListener { updates.about() }
        }, -1, -2)
        sheet.setContentView(androidx.core.widget.NestedScrollView(this).apply { addView(form) })
        sheet.behavior.maxWidth = dp(560)
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.show()
    }
}

