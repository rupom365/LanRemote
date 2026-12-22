package dev.rupom.lanremote.host

import android.app.Activity
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.rupom.lanremote.BuildConfig
import dev.rupom.lanremote.R
import dev.rupom.lanremote.net.LanNetworks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Keeps this phone available to its owner's computers. The page and sign-in stay up until hosting is
 * turned off. The screen is only captured while a signed-in viewer is connected.
 */
@Suppress("DEPRECATION")
class HostService : Service() {
    internal data class Address(val url: String, val mesh: Boolean)
    internal data class Status(val running: Boolean = false, val addresses: List<Address> = emptyList(),
                               val viewer: String? = null, val needsConsent: Boolean = false, val problem: String? = null)

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** Encoders and links are closed here in order. A new session's picture starts after the previous one is gone. */
    private val cleanup = Executors.newSingleThreadExecutor()
    private val config by lazy { HostConfig.get(this) }
    private var server: HostServer? = null
    private var beacon: Beacon? = null
    private var cast: Cast? = null
    private var multicast: WifiManager.MulticastLock? = null
    private val visit by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LanRemote:visit").apply { setReferenceCounted(false) }
    }
    @Volatile private var session: Session? = null
    @Volatile private var width = 0
    @Volatile private var height = 0
    private var density = 0

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android requires this within seconds of every startForegroundService call.
        try { foreground() } catch (e: RuntimeException) {
            Log.w(TAG, "Not allowed in the background", e)
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            OFF -> config.enabled = false
            KICK -> session?.end("The phone ended the session.", atPhone = true)
            GRANT -> intent.getParcelableExtra<Intent>("grant")?.let(::granted)
            CHANGED -> session?.settingsChanged()
        }
        if (!config.enabled || config.password == null) { stopSelf(); return START_NOT_STICKY }
        val current = server
        if (current == null) open() else if (current.port != config.port) move()
        discovery()
        refresh()
        return START_STICKY
    }

    private fun open() {
        try {
            PhoneLink.load()
            server = listen()
        } catch (e: Throwable) {
            Log.w(TAG, "Hosting could not start on port ${config.port}", e)
            config.enabled = false
            status.value = Status(problem = if (e is LinkageError) "This phone cannot load the streaming library."
                else "Port ${config.port} is in use. Choose another default port in Settings.")
            return stopSelf()
        }
        multicast = applicationContext.getSystemService(WifiManager::class.java)?.createMulticastLock("LanRemote:host")
            ?.apply { setReferenceCounted(false) }
        listenForBroadcasts()
        getSystemService(DisplayManager::class.java).registerDisplayListener(displays, main)
        getSystemService(ConnectivityManager::class.java).registerNetworkCallback(NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build(), networks, main)
        // Cloudflare One appears to Android as a VPN.
        getSystemService(ConnectivityManager::class.java).registerNetworkCallback(NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build(), tunnels, main)
        // Sent by Android's network process when the phone's own hotspot or USB tethering changes. It only refreshes the address.
        ContextCompat.registerReceiver(this, tethering, IntentFilter("android.net.conn.TETHER_STATE_CHANGED"), ContextCompat.RECEIVER_EXPORTED)
        ContextCompat.registerReceiver(this, screen, IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        scope.launch { Direct.state.collect { refresh(); session?.sourceChanged() } }
        scope.launch {
            // Some addresses arrive without any news from Android: a late hotspot or tethering address, a split-tunnel VPN.
            // Checking costs one look at the interfaces. Only a difference opens or closes a port.
            while (true) {
                delay(15_000)
                if (addresses().toSet() != server?.addresses) refresh()
            }
        }
        scope.launch { optionsChanged.collect { main.post { session?.apply { keepAwake(); playSound(wanted) } } } }
        scope.launch {
            // The helper ends when the phone restarts. Bring it back without anybody touching the phone, but do
            // not keep trying at full speed: on a new network every attempt shows Android's question again.
            var pause = 30_000L
            while (true) {
                if (Direct.pilot != null || Direct.start(this@HostService)) pause = 30_000L
                else pause = (pause * 2).coerceAtMost(3_600_000L)
                if (withTimeoutOrNull(pause) { Direct.retry.receive() } != null) pause = 30_000L
            }
        }
        scope.launch {
            // Taking a computer off the list also ends what it is doing right now.
            changed.collect { session?.run { if (device != null && config.devices.none { it.id == device }) end("This computer was removed on the phone.", atPhone = true) } }
        }
    }

    /** Sockets keep the network that the app is bound to when they are made. These have to outlive every change. */
    private fun listen(): HostServer {
        val next = HostServer(config.port, page(this), door, greeting = HostTls::greeting) { LanNetworks.unbound(this, it) }
        val wanted = addresses()
        // Failing at every address means another app has the port. With nowhere to listen yet, that shows up later.
        if (wanted.isNotEmpty() && next.listen(wanted).size == wanted.size) {
            next.close()
            throw java.io.IOException("Port ${config.port} is in use")
        }
        return next
    }
    /** Discovery belongs to network access. With that off, the phone does not answer there at all. */
    private fun discovery() {
        if (server == null || !config.lan) { beacon?.close(); beacon = null }
        else if (beacon == null) beacon = runCatching { LanNetworks.unbound(this) { Beacon(door) }.also { it.start() } }
            .onFailure { Log.w(TAG, "Discovery is off", it) }.getOrNull()
        listenForBroadcasts()
    }
    /** The owner chose another port in Settings. */
    private fun move() {
        session?.end("The connection settings were changed on the phone.", atPhone = true)
        server?.close()
        try { server = listen() } catch (e: java.io.IOException) {
            Log.w(TAG, "Port ${config.port} is not available", e)
            config.enabled = false
            stopSelf()
            main.post { status.value = Status(problem = "Port ${config.port} is in use. Choose another default port in Settings.") }
        }
    }

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { listenForBroadcasts(); session?.report() }
    }
    private val tethering = object : BroadcastReceiver() {
        // The address can come a little after the news, and only an address that is known has an open port.
        override fun onReceive(c: Context, i: Intent) { main.postDelayed(::refresh, 1500); main.postDelayed(::refresh, 5000) }
    }
    private val displays = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(id: Int) { if (id == Display.DEFAULT_DISPLAY) measure() }
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) = Unit
    }
    private val tunnels = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) = refresh()
        override fun onLost(network: Network) = refresh()
    }
    private val networks = object : ConnectivityManager.NetworkCallback() {
        private var kicked = -60_000L
        override fun onAvailable(network: Network) {
            // Not on every change: on a network that is not approved yet, each attempt shows Android's question.
            if (Direct.pilot != null || SystemClock.elapsedRealtime() - kicked < 60_000) return
            kicked = SystemClock.elapsedRealtime()
            Direct.retry.trySend(Unit)
        }
        override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) = refresh()
        override fun onLost(network: Network) = refresh()
    }
    /** Receiving broadcasts costs battery, so only do it while somebody may be looking for the phone. */
    private fun listenForBroadcasts() {
        val on = beacon != null && getSystemService(PowerManager::class.java).isInteractive
        multicast?.run { if (on) acquire() else if (isHeld) release() }
    }

    private fun refresh() {
        val current = server ?: return
        val addresses = addresses()
        // Only an address with a route has an open port. A route that is switched off is closed, not just refused.
        val failed = current.listen(addresses)
        for (address in failed) Log.w(TAG, "Port ${config.port} could not be opened at ${address.hostAddress}")
        // Show only the addresses that really listen. Another app may take the port on a network that comes later.
        val open = current.addresses
        status.value = Status(true, addresses.filter { it in open }.map { Address((if (door.secured(it)) "https" else "http") + "://${it.hostAddress}:${config.port}", Route.isMesh(it)) }, session?.name,
            Direct.pilot == null && cast == null, problem = if (failed.isEmpty()) null else "Port ${config.port} is in use" +
                (if (open.isEmpty()) "" else " at " + failed.joinToString { it.hostAddress.orEmpty() }) + ". Choose another default port in Settings.")
        runCatching { foreground() }
    }
    private fun addresses(): List<Inet4Address> = try {
        NetworkInterface.getNetworkInterfaces().asSequence().flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>().filter { door.route(it) != null }.sortedBy(Route::isMesh).toList()
    } catch (_: java.net.SocketException) { emptyList() }

    /** What [HostServer] may ask. Called on its threads. */
    private val door = object : HostServer.Host {
        override fun route(local: Inet4Address): Route? {
            if (!Route.allowed(local, config.lan, config.mesh)) return null
            val mesh = Route.isMesh(local)
            val manager = getSystemService(ConnectivityManager::class.java)
            val usable = LanNetworks.lanNetworks(manager)
            for (network in manager.allNetworks) {
                val link = manager.getLinkProperties(network)?.linkAddresses?.find { it.address == local } ?: continue
                // Mobile networks and other VPNs use private addresses too. Only the local network and Mesh count.
                if (mesh) return if (manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
                    Route(network.networkHandle, link.prefixLength, mesh = true) else null
                return if (network in usable) Route(network.networkHandle, link.prefixLength) else null
            }
            // Not a network Android joined, so it is one the phone provides: hotspot or USB tethering.
            if (mesh) return null
            val own = runCatching { NetworkInterface.getByInetAddress(local) }.getOrNull() ?: return null
            if (own.name.startsWith("rmnet") || own.isPointToPoint) return null
            val prefix = own.interfaceAddresses.find { it.address == local }?.networkPrefixLength?.toInt() ?: return null
            return Route(0, prefix)
        }
        override fun visited() { visit.acquire(15_000) }
        override fun secured(local: Inet4Address) = if (Route.isMesh(local)) config.meshHttps else config.lanHttps
        override fun tls(local: Inet4Address) = HostTls.get(this@HostService).serve(local.hostAddress.orEmpty(), addresses().mapNotNull { it.hostAddress })
        override fun certificate(): ByteArray = HostTls.get(this@HostService).authority().encoded
        override fun hello(secure: Boolean): JSONObject = JSONObject().put("service", "lanremote").put("platform", "android").put("deviceType", "phone")
            .put("name", config.name).put("version", BuildConfig.VERSION_NAME).put("port", config.port).put("https", secure)
            .put("passwordRequired", true).put("passwordSet", config.password != null).put("authenticated", false)
        override fun verifier(device: String?, secure: Boolean) =
            if (device == null) config.password else config.devices.find { it.id == device && (it.secure || !secure) }?.verifier
        override fun viewer() = session?.name

        override fun connect(offer: Offer): String? {
            val answer = CompletableFuture<String?>()
            main.post {
                answer.complete(try {
                    // The settings may have changed while the request was on its way.
                    val now = route(InetAddress.getByName(offer.local) as Inet4Address)
                    if (server == null || now?.network != offer.route.network ||
                        offer.secure != (if (offer.route.mesh) config.meshHttps else config.lanHttps) ||
                        verifier(offer.device, offer.secure)?.stored != offer.stored) null else {
                        // The current viewer stays until the next one has an answer, and passes on how the phone
                        // was found, so it does not go to sleep in between.
                        val next = Session(offer)
                        next.answer(offer)?.also { next.relock = session?.handOver() ?: false; session = next; next.started() }
                    }
                } catch (e: Exception) { Log.e(TAG, "Could not start a session", e); null })
            }
            return runCatching { answer.get(10, TimeUnit.SECONDS) }.getOrNull()
        }
    }

    private fun measure() {
        val dm = DisplayMetrics()
        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
        width = dm.widthPixels
        height = dm.heightPixels
        density = dm.densityDpi
        session?.measured()
    }

    /** One signed-in viewer: screen -> hardware encoder -> TailRTC, and TailRTC -> [Controls]. */
    private inner class Session(offer: Offer) : PhoneLink.Events, ScreenEncoder.Sink {
        /** Id of the remembered computer, also when it was remembered during this session. */
        var device = offer.device
            private set
        /** The phone was locked or asleep when this viewer, or the one it took over from, arrived. */
        var relock = false
        private val offerName = offer.device == null
        @Volatile var name = config.devices.find { it.id == offer.device }?.name ?: offer.peer
            private set
        private val link = PhoneLink(this, ScreenEncoder.MIN_BITRATE, ScreenEncoder.MAX_BITRATE, offer.route.network)
        private val mesh = offer.route.mesh
        private val secure = offer.secure
        /** Ends a session that the new settings would not have allowed. */
        fun settingsChanged() {
            if (!(if (mesh) config.mesh else config.lan) || secure != (if (mesh) config.meshHttps else config.lanHttps))
                end("The connection settings were changed on the phone.", atPhone = true)
        }
        @Volatile private var encoder: ScreenEncoder? = null
        @Volatile private var ended = false
        private var ready = false
        private var sourcing = false
        private var asked = false
        private var dark = false
        private var remembered = device != null
        private var wake: PowerManager.WakeLock? = null
        /** Where the phone's sound plays: "computer", "both" or "phone". [wanted] is the viewer's choice. */
        private var sound = "phone"
        var wanted = "phone"; private set
        private var sender: SoundSender? = null
        private val wifi = mutableListOf<WifiManager.WifiLock>()

        fun answer(offer: Offer): String? = link.answer(offer.sdp, offer.local).also { if (it == null) cleanup.execute { link.close() } }
        fun started() {
            refresh()
            main.postDelayed({ if (!ready) end("The connection timed out.") }, 20_000)
        }

        private fun begin() {
            relock = relock || !getSystemService(PowerManager::class.java).isInteractive || getSystemService(KeyguardManager::class.java).isKeyguardLocked
            // Wi-Fi power saving holds incoming packets for up to a few beacons, which is felt on every tap.
            val manager = applicationContext.getSystemService(WifiManager::class.java)
            val modes = if (Build.VERSION.SDK_INT >= 29) listOf(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WifiManager.WIFI_MODE_FULL_HIGH_PERF)
                else listOf(WifiManager.WIFI_MODE_FULL_HIGH_PERF)
            for (mode in modes) runCatching { wifi += manager.createWifiLock(mode, "LanRemote:session").apply { acquire() } }
            wakeUp()
            keepAwake()
            Controls.allowed = config.allowControl
            if (Direct.pilot == null) Direct.retry.trySend(Unit)
            measure()
            source()
            playSound(wanted)
            tick.run()
        }
        /** Lights the screen. Whether it then stays lit is up to [keepAwake]. */
        private fun wakeUp() {
            val power = getSystemService(PowerManager::class.java)
            if (!power.isInteractive) runCatching { Direct.pilot?.key(KeyEvent.KEYCODE_WAKEUP, 0) }
            wake?.let { if (it.isHeld) it.release() }
            @Suppress("DEPRECATION")
            wake = power.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "LanRemote:session")
                .apply { setReferenceCounted(false); acquire(if (config.stayAwake) 12 * 60 * 60 * 1000L else 3000L) }
            keepAwake()
        }
        /**
         * With Keep the phone awake, the screen stays on for as long as the viewer is connected. Both hold it: the app, and
         * the helper of direct control, which battery managers such as Xiaomi's leave alone. Otherwise the screen goes off
         * after its usual timeout.
         */
        /** RTP time of the session's sound: 48 kHz since it began, the same for every sender. */
        private val soundClock = SystemClock.elapsedRealtimeNanos()
        /**
         * The choices this phone offers. The sound needs direct control and Android's Opus encoder. Android 11 would need a
         * visible activity to record. A viewer that may only watch leaves the phone's sound where it is.
         */
        private fun sounds(): List<String> = when {
            Direct.pilot == null || SoundSender.encoderName == null || Build.VERSION.SDK_INT < 31 || !Controls.allowed -> listOf("phone")
            Build.VERSION.SDK_INT < 33 -> listOf("computer", "phone")
            else -> listOf("computer", "both", "phone")
        }
        fun playSound(choice: String) {
            if (ended) return
            wanted = choice
            val offered = sounds()
            var next = if (choice in offered) choice else if (choice == "both" && "computer" in offered) "computer" else "phone"
            if (next == sound && (next == "phone" || sender != null)) return report()
            sender?.close(); sender = null
            if (next != "phone") {
                val pcm = runCatching { Direct.pilot?.sound(if (next == "both") 2 else 1) }.getOrNull()
                if (pcm == null && next == "both") return playSound("computer").also { wanted = "both" }
                if (pcm == null) next = "phone"
                else sender = SoundSender(pcm, link, (SystemClock.elapsedRealtimeNanos() - soundClock) * 48 / 1_000_000 / 960 * 960) { gone ->
                    main.post { if (sender === gone && !ended) { sender = null; sound = "phone"; report() } }
                }
            } else runCatching { Direct.pilot?.sound(0) }
            sound = next
            report()
        }
        fun keepAwake() {
            if (ended) return
            val on = config.stayAwake
            wake?.let { lock -> if (!on && lock.isHeld) lock.release() else if (on && !lock.isHeld) lock.acquire(12 * 60 * 60 * 1000L) }
            runCatching { Direct.pilot?.awake(on) }
        }

        /** Starts the picture as soon as something can provide it. */
        fun source() {
            if (ended || !ready || sourcing) return
            val screen = Direct.pilot?.let(Direct::Screen) ?: cast ?: return askConsent()
            asked = false
            sourcing = true
            cleanup.execute {
                if (ended) return@execute
                val next = ScreenEncoder(screen, link.highProfile, this)
                // The first estimate arrives before the encoder exists and is not repeated while it holds.
                link.stats?.target?.takeIf { it > 0 }?.let(next::bitrate)
                encoder = next
                main.post { measured(); report() }
            }
        }
        /** The helper came or went, or casting was stopped. */
        fun sourceChanged() {
            if (ended || !ready) return
            cleanup.execute { encoder?.stop(); encoder = null }
            sourcing = false
            if (Direct.pilot == null) dark = false
            keepAwake()
            playSound(wanted) // the helper came back, or went
            source()
            report()
        }
        private fun askConsent() {
            if (asked) return
            asked = true
            ConsentActivity.ask(this@HostService)
            report()
        }
        fun measured() { encoder?.show(width, height, density) }

        fun report() {
            if (ended || !ready) return
            val control = Controls.allowed && Controls.available
            val encode = encoder?.takeDelay()?.let { Math.round(it * 10) / 10.0 }
            link.send(JSONObject().put("name", config.name).put("control", control).put("typing", control && Controls.typing)
                .put("direct", Direct.pilot != null).put("dark", dark)
                .put("screen", if (getSystemService(PowerManager::class.java).isInteractive) "on" else "off")
                .put("locked", getSystemService(KeyguardManager::class.java).isKeyguardLocked)
                .put("consent", asked).put("remembered", remembered)
                .put("sound", sound).put("sounds", org.json.JSONArray(sounds())).put("encode", encode ?: JSONObject.NULL).toString())
        }
        private val tick = object : Runnable {
            override fun run() {
                if (ended) return
                if ((link.stats?.quiet ?: 0) > 10_000) return end("The computer went away.")
                report()
                main.postDelayed(this, 1000)
            }
        }

        fun handOver(): Boolean = relock.also { relock = false; end("Another computer took over.") }

        /** [atPhone] is true when somebody holding the phone ended it. Locking it in their hand would be wrong. */
        fun end(reason: String, atPhone: Boolean = false) {
            if (ended) return
            ended = true
            Controls.allowed = false
            Controls.release()
            if (session === this) session = null
            // Give the goodbye time to leave. A viewer that misses it waits several seconds to find out.
            link.send("end $reason")
            if (dark) runCatching { Direct.pilot?.panel(true) }
            // Leave the phone the way it was found.
            if (relock && !atPhone) {
                if (Direct.injects) runCatching { Direct.pilot?.key(KeyEvent.KEYCODE_SLEEP, 0) } else GestureService.current?.global("sleep")
            }
            for (lock in wifi) runCatching { lock.release() }
            runCatching { wake?.release() }
            runCatching { Direct.pilot?.awake(false) }
            sender?.close(); sender = null
            if (sound != "phone") runCatching { Direct.pilot?.sound(0) }
            cleanup.execute {
                if (ready) SystemClock.sleep(60)
                // Order matters: the encoder feeds the link.
                encoder?.stop()
                link.close()
            }
            refresh()
        }

        // PhoneLink.Events, on the network thread.
        override fun connected() { main.post { if (!ready && !ended) { ready = true; begin() } } }
        override fun disconnected() { main.post { end("The computer went away.") } }
        override fun keyframe() { encoder?.keyframe() }
        override fun bitrate(bps: Int) { encoder?.bitrate(bps) }
        override fun message(data: ByteArray) {
            val text = String(data, Charsets.UTF_8)
            when (text.substringBefore(' ')) {
                "stop" -> main.post { end("The viewer disconnected.") }
                "hello" -> main.post { report() }
                "name" -> main.post {
                    if (offerName) { name = text.drop(5).take(60).filter { it >= ' ' }.ifBlank { name }; refresh() }
                }
                "remember" -> main.post { remember() }
                "forget" -> main.post { device?.let { config.forget(it); device = null; changed.value++ } }
                "ask" -> main.post { if (!ended && ready && asked) { asked = false; source() } }
                "wake" -> main.post { if (!ended) { wakeUp(); report() } }
                "dark" -> main.post { darken(text.endsWith("1")) }
                "audio" -> main.post { wanted = text.substringAfter(' '); if (ready) playSound(wanted) }
                "o" -> if (Controls.allowed) Controls.look(text, width, height, link::send)
                else -> if (Controls.allowed) Controls.submit(this@HostService, text, width, height)
            }
        }
        private fun remember() {
            if (ended || !ready || remembered) return
            remembered = true
            val (id, secret) = config.remember(name, secure)
            device = id
            link.send(JSONObject().put("device", id).put("secret", secret).toString())
            changed.value++
        }
        private fun darken(on: Boolean) {
            if (ended || !Controls.allowed) return
            if (runCatching { Direct.pilot?.panel(!on) }.getOrNull() == true) dark = on
            report()
        }

        // ScreenEncoder.Sink, on the encoder thread.
        override fun frame(buffer: ByteBuffer, offset: Int, size: Int, micros: Long, key: Boolean, sps: ByteArray?, pps: ByteArray?) {
            link.frame(buffer, offset, size, micros, key, sps, pps)
        }
        override fun failed(error: Exception) {
            Log.e(TAG, "The encoder stopped", error)
            // Losing the helper or the casting permission also fails the encoder. Those have their own recovery.
            main.postDelayed({ if (sourcing && (Direct.pilot != null || cast != null)) end("The phone could not stream its screen.") }, 1500)
        }
    }

    /** Screen casting, for phones without direct control. One consent covers every session until Android ends it. */
    private inner class Cast(private val projection: MediaProjection) : MediaProjection.Callback(), ScreenEncoder.Screen {
        private var display: VirtualDisplay? = null
        override fun show(surface: Surface, width: Int, height: Int, density: Int) {
            val current = display
            // Android 14 allows one virtual display per consent, so every later size must reuse it.
            if (current == null) {
                display = checkNotNull(projection.createVirtualDisplay("LanRemote", width, height, density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, main))
            } else {
                current.resize(width, height, density)
                current.surface = surface
            }
        }
        override fun hide() { display?.surface = null }
        override fun onStop() {
            if (cast !== this) return
            cast = null
            close()
            refresh()
            if (Direct.pilot == null) session?.sourceChanged()
        }
        fun close() {
            runCatching { projection.unregisterCallback(this) }
            runCatching { display?.release() }
            runCatching { projection.stop() }
        }
    }
    private fun granted(grant: Intent) {
        try {
            foreground(casting = true)
            val projection = checkNotNull(getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, grant))
            val old = cast
            cast = Cast(projection).also { projection.registerCallback(it, main) }
            // A second consent replaces the first, and so must the running picture.
            if (old != null && Direct.pilot == null) session?.sourceChanged() else session?.source()
            old?.let { cleanup.execute(it::close) }
            getSystemService(NotificationManager::class.java).cancel(ConsentActivity.NOTE)
        } catch (e: RuntimeException) { Log.w(TAG, "Casting was not allowed", e) }
    }

    private fun foreground(casting: Boolean = cast != null) {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Phone hosting", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        val viewer = session?.name
        val open = PendingIntent.getActivity(this, 1, Intent(this, HostActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        fun action(id: Int, name: String) = PendingIntent.getService(this, id,
            Intent(this, HostService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE)
        val addresses = status.value.addresses
        val reach = HostConfig.Reach.of(config.lan, config.mesh, addresses.any { !it.mesh }, addresses.any { it.mesh })
        val note = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_link_pc).setOngoing(true).setContentIntent(open)
            .setContentTitle(viewer?.let { "In use by $it" } ?: when (reach) {
                HostConfig.Reach.NOBODY -> "Nobody can connect"
                HostConfig.Reach.NETWORK -> "Available on your network"
                HostConfig.Reach.MESH -> "Available over Mesh"
                HostConfig.Reach.WAITING_FOR_NETWORK -> "Waiting for Wi-Fi"
                HostConfig.Reach.WAITING_FOR_MESH -> "Waiting for Mesh"
            })
            .setContentText(if (viewer != null) "It can see this phone's screen." else when (reach) {
                HostConfig.Reach.NOBODY -> "Turn on network or Mesh access in LanRemote."
                HostConfig.Reach.NETWORK -> addresses.first { !it.mesh }.url
                HostConfig.Reach.MESH -> addresses.first { it.mesh }.url
                HostConfig.Reach.WAITING_FOR_NETWORK -> status.value.problem ?: "Join a Wi-Fi network, or turn on the hotspot."
                HostConfig.Reach.WAITING_FOR_MESH -> status.value.problem ?: "Open Cloudflare One on this phone and connect."
            })
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .apply { if (viewer != null) addAction(0, "End session", action(2, KICK)) }
            .addAction(0, "Turn off hosting", action(3, OFF)).build()
        var type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        if (casting && Build.VERSION.SDK_INT >= 29) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        ServiceCompat.startForeground(this, 417, note, type)
    }

    override fun onDestroy() {
        val opened = server != null
        server?.close()
        server = null
        session?.end("Hosting was turned off.", atPhone = true)
        beacon?.close()
        if (opened) {
            runCatching { unregisterReceiver(screen) }
            runCatching { unregisterReceiver(tethering) }
            runCatching { getSystemService(DisplayManager::class.java).unregisterDisplayListener(displays) }
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networks) }
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(tunnels) }
            status.value = Status()
        }
        multicast?.run { if (isHeld) release() }
        scope.cancel()
        val casting = cast
        cast = null
        cleanup.execute { casting?.close() }
        cleanup.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PhoneHost"
        private const val CHANNEL = "phone_host"
        const val OFF = "off"
        const val KICK = "kick"
        const val GRANT = "grant"
        const val CHANGED = "changed"
        internal val status = MutableStateFlow(Status())
        /** Counts changes to Keep the phone awake and Allow control, so a session applies them at once. */
        internal val optionsChanged = MutableStateFlow(0)
        /** Counts changes to the remembered computers. */
        internal val changed = MutableStateFlow(0)

        fun start(context: Context, action: String? = null, grant: Intent? = null) {
            ContextCompat.startForegroundService(context, Intent(context, HostService::class.java).setAction(action).putExtra("grant", grant))
        }

        /** Opening the app brings hosting back after Android or a battery manager stopped it. */
        fun resume(context: Context) {
            if (status.value.running || !HostConfig.get(context).enabled) return
            runCatching { start(context) }.onFailure { Log.w(TAG, "Hosting could not resume", it) }
        }

        internal fun page(context: Context): Map<String, PageFile> {
            fun read(name: String) = context.assets.open("phone/$name").use { it.readBytes() }
            return mapOf("/" to PageFile("text/html; charset=utf-8", read("index.html")),
                "/setup.html" to PageFile("text/html; charset=utf-8", read("setup.html")),
                "/setup.js" to PageFile("text/javascript; charset=utf-8", read("setup.js")),
                "/app.js" to PageFile("text/javascript; charset=utf-8", read("app.js")),
                "/app.css" to PageFile("text/css; charset=utf-8", read("app.css")),
                "/icon.svg" to PageFile("image/svg+xml", read("icon.svg")))
        }
    }
}

/** Brings hosting back after a restart or an app update. */
class HostReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val config = HostConfig.get(context)
        val updated = intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (!config.enabled || !(updated || config.startOnBoot && intent.action == Intent.ACTION_BOOT_COMPLETED)) return
        runCatching { HostService.start(context) }.onFailure { Log.w("PhoneHost", "Android did not allow hosting to start", it) }
    }
}
