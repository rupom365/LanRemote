package dev.rupom.lanremote

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetBehavior
import android.os.Bundle
import android.text.InputType
import android.view.*
import android.webkit.WebView
import android.webkit.WebViewClient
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
            stretch(label("Devices", 30, true).apply { letterSpacing = -0.035f })
            addView(icon(R.drawable.ic_reload, "Refresh devices") { refresh(true) })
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
        library.addView(action("Add device") { edit(null) }.apply {
            setIconResource(R.drawable.ic_plus)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
        }, -1, -2)
        library.addView(MaterialButton(this, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            text = "Control this phone"
            isAllCaps = false
            setIconResource(R.drawable.ic_link_pc)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            setOnClickListener { startActivity(Intent(this@MainActivity, dev.rupom.lanremote.host.HostActivity::class.java)) }
        }, -1, -2)
        if (!wide) network.gap(24)
        network.addView(section("Nearby devices"))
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
        dev.rupom.lanremote.host.HostService.resume(this)
        if (requestedOrientation != settings.orientation) requestedOrientation = settings.orientation
        refresh(settings.autoDiscover)
    }

    override fun onPause() {
        scan?.cancel()
        super.onPause()
    }

    private fun CoroutineScope.routeLabel(ep: Endpoint): LinearLayout {
        val badge = label(getString(R.string.status_checking), 12, true).apply {
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        fun update(text: String, fg: Int, bg: Int) {
            badge.text = text
            badge.setTextColor(fg)
            badge.background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(bg)
            }
        }
        launch {
            var address = ep
            while (isActive) {
                val missingRoute = ep.isMesh() && LanNetworks.meshNetwork(ep) == null
                val result = if (missingRoute) null else HostApi.probe(address, if (ep.isMesh()) 4000 else 2200)
                if (result is HelloResult.Ok) {
                    address = address.copy(https = result.secure)
                    if (result.secure) update("Encrypted · HTTPS", getColor(R.color.md_on_primary_container), getColor(R.color.md_primary_container))
                    else update("HTTP · No TLS", 0xff744500.toInt(), 0xffffedc5.toInt())
                } else {
                    val message = when (result) {
                        null -> "Check Mesh route"
                        HelloResult.CertificateError -> "Check certificate"
                        HelloResult.TlsError -> "Check HTTPS"
                        HelloResult.Denied -> "Access denied"
                        else -> getString(R.string.status_offline)
                    }
                    update(message, getColor(R.color.md_on_surface_variant), getColor(R.color.md_surface_variant))
                }
                delay(12000)
            }
        }
        return column().apply {
            val suffix = if (ep.port == Computer.DEFAULT_PORT) "" else "  ·  Port " + ep.port
            addView(label(ep.host + suffix, 13).apply { typeface = Typeface.MONOSPACE })
            addView(badge, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun CoroutineScope.card(parent: LinearLayout, pc: Computer, known: Boolean) {
        val item = surface()
        val body = column(16)
        val heading = row()
        val visual = ImageView(this@MainActivity).apply {
            setImageResource(if (pc.isPhone) R.drawable.ic_phone else R.drawable.ic_computer)
            setColorFilter(getColor(R.color.md_primary))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(getColor(R.color.md_primary_container))
            }
        }
        heading.addView(visual, dp(44), dp(44))
        heading.addView(Space(this@MainActivity), dp(12), 1)
        heading.stretch(column().apply {
            addView(label(pc.displayName, 18, true).apply {
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            addView(label((if (pc.isPhone) "Phone  ·  " else "") + if (pc.endpoint.isMesh()) "Cloudflare Mesh" else "Local network", 13))
        })
        if (known && pc.hasWakeIp) heading.addView(icon(R.drawable.ic_wake_pc,
            "Wake " + pc.displayName) { wake(pc) }.apply {
            setColorFilter(getColor(R.color.md_primary))
        })
        if (known) heading.addView(icon(R.drawable.ic_more,
            getString(R.string.cd_more_options, pc.displayName)) { options(pc) })
        body.addView(heading)
        body.gap(14)
        body.addView(View(this@MainActivity).apply { setBackgroundColor(getColor(R.color.md_outline_variant)) }, -1, 1)
        body.gap(6)
        body.addView(row().apply {
            stretch(this@card.routeLabel(pc.endpoint))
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
                stretch(this@card.routeLabel(remote))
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
    }

    private fun emptyLibrary() {
        val body = column(20).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(ImageView(context).apply { setImageResource(R.drawable.desk) }, dp(188), dp(108))
            gap(12)
            addView(label("Connect your first device", 20, true).apply { gravity = Gravity.CENTER })
            addView(label("Control a PC or another phone. Enter the address LanRemote shows there, or choose a nearby device.", 14).apply {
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
            for (pc in computers) card(saved, pc, true)
            val message = label(if (discover) "Looking for devices…" else "Tap Refresh to search this network.")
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
                            host.port, host.passwordRequired, host.deviceType, 0, emptyList(), https = host.https, customPort = host.port.takeUnless { it == port }), false)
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
        // A phone's page keeps its own sign-in. Only a page of the same address can remove that.
        if (pc.isPhone) listOfNotNull(pc.endpoint, pc.mesh).distinct().forEach(::forgetPages)
    }

    private fun forgetPages(address: Endpoint) {
        forgetPage(address.copy(https = false))
        forgetPage(address.copy(https = true))
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun forgetPage(address: Endpoint) {
        val page = WebView(this)
        page.settings.javaScriptEnabled = true
        page.settings.domStorageEnabled = true
        page.settings.blockNetworkLoads = true
        page.webViewClient = object : WebViewClient() {
            // Storage is written a moment after the page has finished. This view is on no screen, so its own queue never runs.
            override fun onPageFinished(view: WebView, url: String) { window.decorView.postDelayed({ view.destroy() }, 1000) }
        }
        page.loadDataWithBaseURL(address.origin + "/", "<script>localStorage.removeItem('lanremote-device')</script>", "text/html", "utf-8", null)
    }

    private fun wake(pc: Computer) {
        if (!pc.canWake) {
            dialog().setTitle("Wake-on-LAN needs a MAC address")
                .setMessage("Connect to this PC on the LAN once to learn its MAC address, or enter it in Edit device.")
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.menu_edit) { _, _ -> edit(pc) }.show()
            return
        }
        lifecycleScope.launch {
            toast(if (WakeOnLan.send(applicationContext, pc)) "Wake request sent" else "Could not send wake request")
        }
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
                getString(R.string.action_wake) -> wake(pc)
            }
        }.show()
    }

    private fun edit(pc: Computer?) {
        val name = field("Name (optional)", pc?.name.orEmpty())
        val alternateRoute = pc?.mesh?.takeUnless { it == pc.endpoint }
        val address = field("IP address", pc?.host.orEmpty())
        val mesh = field("Mesh IP (optional)", alternateRoute?.host.orEmpty())
        fun portField(value: Int?) = field("Port", value?.toString().orEmpty()).apply {
            editText!!.inputType = InputType.TYPE_CLASS_NUMBER
            editText!!.filters = arrayOf(android.text.InputFilter.LengthFilter(5))
        }
        val primaryPort = portField(pc?.customPort)
        val meshPort = portField(pc?.customMeshPort)
        val wakeIp = field("Wake IP (optional)", pc?.wakeIp.orEmpty())
        val wakePort = portField(pc?.wakePort)
        val wakeMac = field("MAC address (optional)", pc?.wakeMac.orEmpty()).apply {
            helperText = if (pc?.primaryMac != null) "Leave blank to use learned adapters."
                else "Enter the network adapter MAC or connect locally once to learn it."
        }
        fun addressRow(ip: TextInputLayout, number: TextInputLayout) = row().apply {
            stretch(ip)
            addView(Space(context), dp(8), 1)
            addView(number, dp(88), -2)
        }
        val form = column(20).apply {
            addView(addressRow(address, primaryPort))
            gap(8)
            addView(name)
            gap(12)
            addView(addressRow(mesh, meshPort))
            addView(label("Blank ports follow Settings → Default port.", 13))
            gap(18)
            addView(label("Wake-on-LAN", 16, true))
            addView(label("Enter a device or broadcast IP to show the wake button. The default UDP port is 9.", 13))
            addView(addressRow(wakeIp, wakePort))
            addView(wakeMac)
        }
        val prompt = dialog().setTitle(if (pc == null) getString(R.string.sheet_add_title) else getString(R.string.sheet_edit_title))
            .setView(ScrollView(this).apply { addView(form) }).setNegativeButton(getString(R.string.action_cancel), null)
            .setPositiveButton(getString(R.string.action_save), null).show()
        prompt.getButton(-1).setOnClickListener {
            val primary = primaryPort.value().ifBlank { port.toString() }.toIntOrNull()
            if (primary == null || !isLanPort(primary)) {
                primaryPort.error = "Invalid port"
                return@setOnClickListener
            }
            val secondary = meshPort.value().ifBlank { port.toString() }.toIntOrNull()
            if (secondary == null || !isLanPort(secondary)) {
                meshPort.error = "Invalid port"
                return@setOnClickListener
            }
            val destination = wakeIp.value().trim().ifEmpty { null }
            val udpPort = wakePort.value().toIntOrNull()
            val mac = MacAddress.normalize(wakeMac.value().trim())
            if (destination != null && !LanNetworks.isIpv4Literal(destination)) {
                wakeIp.error = "Enter an IPv4 address"
                return@setOnClickListener
            }
            if (wakePort.value().isNotBlank() && (udpPort == null || udpPort !in 1..65535)) {
                wakePort.error = "1–65535"
                return@setOnClickListener
            }
            if (wakeMac.value().isNotBlank() && mac == null) {
                wakeMac.error = "Use a MAC such as 00:11:22:33:44:55"
                return@setOnClickListener
            }
            fun parseAddress(input: String, fallback: Int, previous: Endpoint?): Endpoint? {
                val parsed = Endpoint.parse(input, fallback) ?: return null
                return if (previous?.host == parsed.host && previous.port == parsed.port)
                    parsed.copy(https = previous.https || parsed.https) else parsed
            }
            val ep = if (address.value().isBlank()) parseAddress(mesh.value(), secondary, pc?.mesh)
                else parseAddress(address.value(), primary, pc?.endpoint)
            if (ep == null || (!ep.isLocal() && !ep.isMesh())) {
                address.error = "Enter a LAN or Mesh IPv4 address and valid port"
                return@setOnClickListener
            }
            val alternate = parseAddress(mesh.value(), secondary, pc?.mesh)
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
                address.error = "This device is already saved"
                return@setOnClickListener
            }
            val title = name.value().trim()
            val sameHost = pc != null && pc.host == ep.host && pc.port == ep.port
            if (pc != null && !sameHost) forget(pc)
            if (pc != null && sameHost && pc.https != ep.https) {
                SessionCookies.clear(pc.endpoint)
                if (!ep.https) secrets.removePassword(pc.id)
            }
            val base = pc?.takeIf { sameHost } ?: Computer(pc?.id ?: ComputerStore.newId(),
                "", false, ep.host, ep.port, true, null, 0, emptyList())
            if (pc?.mesh != remote) pc?.mesh?.let(SessionCookies::clear)
            // Comparing without the protocol keeps the sign-in when only that changed.
            if (pc != null && sameHost && pc.isPhone)
                pc.mesh?.takeIf { it.host != remote?.host || it.port != remote.port }?.let(::forgetPages)
            fun overrideFor(ip: TextInputLayout, number: TextInputLayout, parsed: Endpoint): Int? {
                val inline = ip.value().substringAfter("://").substringBefore('/').contains(':')
                return parsed.port.takeIf { number.value().isNotBlank() || inline }
            }
            val custom = if (address.value().isBlank()) overrideFor(mesh, meshPort, ep)
                else overrideFor(address, primaryPort, ep)
            store.upsert(base.copy(name = title, customName = title.isNotEmpty(), mesh = remote, https = ep.https,
                customPort = custom,
                customMeshPort = remote?.takeUnless { ep.isMesh() }?.let { overrideFor(mesh, meshPort, it) },
                wakeIp = destination, wakePort = udpPort, wakeMac = mac))
            prompt.dismiss()
            refresh(settings.autoDiscover)
        }
    }

    /**
     * A phone's page takes the password, so a phone that proved itself over HTTPS may not fall back to HTTP unnoticed.
     * @return true if the owner is being asked.
     */
    private fun asksToLeaveHttps(pc: Computer, ep: Endpoint, result: HelloResult.Ok): Boolean {
        if (!ep.https || result.secure || !pc.isPhone) return false
        dialog().setTitle("Continue without HTTPS?")
            .setMessage(pc.displayName + " used HTTPS before and now answers without it. If nobody turned HTTPS off there, " +
                "another device may be pretending to be it and could read what you enter.")
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton("Continue") { _, _ ->
                val updated = useProtocol(pc, ep, result)
                // Afterwards, when the job that found this has ended.
                window.decorView.post { if (ep.isMesh()) connectMesh(updated, ep.copy(https = false)) else connect(updated) }
            }.show()
        return true
    }

    private fun connectionError(endpoint: Endpoint, result: HelloResult, pc: Computer) {
        val phone = pc.isPhone
        val unknown = pc.deviceType == null // added by address and never reached
        val route = if (endpoint.isMesh()) "Mesh" else "LAN"
        val reason = when (result) {
            HelloResult.CertificateError -> if (phone) "This device does not trust the other phone yet. There, open Control this phone, Encryption, and share the certificate to this device. Compare the fingerprint, then install it in Android settings under Install a certificate, CA certificate."
                else if (unknown) "This device does not trust the other one yet. On a phone, open Control this phone, Encryption, and share the certificate to this device. On a PC, get it from the Network page. Compare the fingerprint, then install it in Android settings as a CA certificate."
                else "The certificate is not trusted or does not match this IP. Verify the PC's CA fingerprint and install its current CA in Android settings."
            HelloResult.TlsError -> "The HTTPS handshake failed. Check Require HTTPS on $route on the PC and verify its certificate."
            HelloResult.Denied -> "The PC refused $route access. Check the host's access settings."
            HelloResult.NotLanRemote -> "The address did not return a LanRemote response. Check the port."
            else -> if (phone) "Check that hosting is on under Control this phone on the other phone, and that both are on the same network."
                    else if (unknown) "Check the address and that LanRemote accepts connections there. On a phone, turn on Control this phone."
                    else if (endpoint.isMesh()) "The Mesh route is present. Check the PC's Mesh URL, access settings and firewall."
                    else "Check the PC address, port and Wi-Fi."
        }
        dialog().setTitle("$route connection failed").setMessage(endpoint.display + "\n\n" + reason)
            .setPositiveButton(android.R.string.ok, null).show()
    }

    private fun useProtocol(pc: Computer, ep: Endpoint, hello: HelloResult.Ok): Computer {
        if (hello.secure == ep.https) return pc
        SessionCookies.clear(ep)
        val updated = pc.withHttpsFor(ep, hello.secure)
        store.update(pc.id) { it.withHttpsFor(ep, hello.secure) }
        if (store.get(pc.id) != null) refresh(false)
        return updated
    }

    private fun connectMesh(savedPc: Computer, address: Endpoint) {
        if (connection?.isActive == true) return
        val network = LanNetworks.meshNetwork(address)
            ?: return toast("No active VPN route to this Mesh IP. Check Cloudflare One, Traffic and DNS, and the Mesh address.")
        connection = lifecycleScope.launch {
            val result = HostApi.probe(address, 4500)
            if (LanNetworks.meshNetwork(address) != network) return@launch toast("Mesh route changed. Reconnect.")
            if (result !is HelloResult.Ok) return@launch connectionError(address, result, savedPc)
            if (asksToLeaveHttps(savedPc, address, result)) return@launch
            val pc = useProtocol(savedPc, address, result)
            val remote = address.copy(https = result.secure)
            // A phone's page signs in by itself, also over Mesh.
            val phone = result.info.platform == "android"
            result.info.deviceType?.let { type -> if (type != pc.deviceType) store.update(pc.id) { it.copy(deviceType = type) } }
            val login = if (phone) null else HostApi.trust(remote, pc.id, false)
            if (login == null && !phone) {
                val info = result.info
                if (LanNetworks.meshNetwork(remote) != network) return@launch toast("Mesh network changed. Reconnect.")
                if (info.meshPassword) return@launch signIn(pc, info, remote, network)
                dialog().setTitle("Connect over Mesh")
                    .setMessage("Ask the host to enable password sign-in or start pairing. On Windows, open Cloudflare Mesh and choose Pair device.")
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton("Pair with PC") { _, _ -> pairMesh(pc, remote) }.show()
                return@launch
            }
            if (LanNetworks.meshNetwork(remote) != network) return@launch toast("Mesh network changed. Reconnect.")
            login?.let { SessionCookies.install(remote, it.cookies) }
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

    private fun connect(savedPc: Computer) {
        val ep = savedPc.endpoint
        if (ep.isMesh()) return connectMesh(savedPc, ep)
        if (connection?.isActive == true) return
        if (!ep.isLocal()) return toast("Use a private IPv4 address")
        connection = lifecycleScope.launch {
            val result = HostApi.probe(ep, 3500)
            if (result !is HelloResult.Ok) return@launch connectionError(ep, result, savedPc)
            if (asksToLeaveHttps(savedPc, ep, result)) return@launch
            val pc = useProtocol(savedPc, ep, result)
            val cookie = SessionCookies.header(pc.endpoint)
            val info = if (!result.info.deviceTrust && cookie != null)
                (HostApi.hello(pc.endpoint, 3500, cookie) as? HelloResult.Ok)?.info ?: result.info
                else result.info
            when {
                // A phone's page signs in by itself. The password never leaves it, so do not ask for it here.
                info.platform == "android" -> open(pc, info)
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
        val previous = if (vpn == null && target.https) secrets.getPassword(pc.id) else null
        password.editText!!.setText(previous)
        val remember = CheckBox(this).apply { text = getString(R.string.switch_remember); isChecked = previous != null }
        val form = column(20).apply {
            addView(label(target.display))
            addView(password)
            if (vpn == null && target.https) addView(remember)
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
                        if (target.https) {
                            if (!save) secrets.removePassword(pc.id)
                            else if (!secrets.setPassword(pc.id, value)) toast("Could not store password")
                        }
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
            store.applyDefaultPort(number)
            if (dev.rupom.lanremote.host.HostService.status.value.running) dev.rupom.lanremote.host.HostService.start(this)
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

