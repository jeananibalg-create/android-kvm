package com.kvm.mouse

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.View
import android.view.WindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class KvmService : Service() {

    companion object {
        const val ACTION_ABORT = "com.kvm.mouse.ABORT"
        private const val CHANNEL = "kvm"
        private const val EXIT_PUSH = 16f
        private const val IDLE_HIDE_MS = 3500L

        @Volatile private var instance: KvmService? = null

        fun diagnose(): String {
            val p = instance?.priv
                ?: return "Serviço parado ou Shizuku não conectado.\nInicie o serviço e autorize o Shizuku."
            return try {
                p.diagnose()
            } catch (t: Throwable) {
                "Falha ao consultar o Shizuku: ${t.message}"
            }
        }

        fun testEnter(edge: Edge): Boolean = instance?.simulateEnter(edge) ?: false
    }

    private val isMaster = KvmState.isMaster.value
    private lateinit var wm: WindowManager
    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val bg = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var priv: IPrivileged? = null
    private var socket: DatagramSocket? = null
    private var cpuLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var mcastLock: WifiManager.MulticastLock? = null

    // ---- Mestre ----
    private val strips = mutableListOf<View>()
    private var screenW = 1080
    private var screenH = 2400
    @Volatile private var remotePeer: PeerDevice? = null
    @Volatile private var remoteActive = false
    @Volatile private var grabbed = false
    @Volatile private var pendingSession = 0
    @Volatile private var lastPing = 0L

    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_PRESENT && isMaster) {
                if (remotePeer != null) {
                    abortRemote("Tela do Mestre desbloqueada")
                }
                KvmState.armed = true
                rebuildStrips()
            }
        }
    }

    // ---- Escravo ----
    @Volatile private var active = false
    @Volatile private var cursorVisible = false
    @Volatile private var lastSlaveInputMs = 0L
    @Volatile private var lastMoveLogMs = 0L
    @Volatile private var slaveButtons = 0
    @Volatile private var enteredAtMs = 0L
    @Volatile private var activeLayerName = "NENHUMA"

    @Volatile private var fallbackCursorView: OneUiPointerView? = null
    private var fallbackCursorLp: WindowManager.LayoutParams? = null
    private val fallbackDirty = AtomicBoolean(false)
    @Volatile private var fallbackTargetX = 0f
    @Volatile private var fallbackTargetY = 0f
    @Volatile private var fallbackTargetVisible = false

    private var entry: Edge? = null
    private var masterAddr: InetAddress? = null
    private var lastSession = 0
    private var px = 0f
    private var py = 0f
    private var push = 0f
    private var reportsInSession = 0
    @Volatile private var spanW = 1080f
    @Volatile private var spanH = 2400f
    @Volatile private var activeDisplayId = Display.DEFAULT_DISPLAY
    private var syncedSpeed = 0
    private var moveScaleX = 1f
    private var moveScaleY = 1f

    // ---- Shizuku ----
    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(packageName, PrivilegedService::class.java.name))
            .daemon(false).processNameSuffix("kvm").debuggable(false).version(515)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val p = IPrivileged.Stub.asInterface(service)
            priv = p
            KvmState.shizuku.value = true
            KvmState.log("Shizuku: serviço privilegiado conectado")
            if (!isMaster) {
                bg.launch {
                    val res = runCatching {
                        p.ensureAccessibilityOverlay(packageName, KvmCursorAccessibilityService::class.java.name)
                    }.getOrElse { "ERRO (${it.message})" }
                    KvmState.log("ativando camada acima do painel superior: $res")
                    delay(350)
                    val layer = resolveCurrentLayerLabel(p)
                    KvmState.log("camada visual pronta no escravo: $layer")
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            priv = null
            activeLayerName = "DESCONECTADA"
            KvmState.shizuku.value = false
            if (isMaster) abortRemote("Shizuku desconectou") else deactivate()
        }
    }

    private val binderListener = Shizuku.OnBinderReceivedListener { bindPrivileged() }
    private val permListener = Shizuku.OnRequestPermissionResultListener { _, result ->
        if (result == PackageManager.PERMISSION_GRANTED) bindPrivileged()
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = onDisplaysChanged()
        override fun onDisplayRemoved(displayId: Int) = onDisplaysChanged()
        override fun onDisplayChanged(displayId: Int) = onDisplaysChanged()
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        wm = getSystemService(WindowManager::class.java)
        KvmState.armed = true
        measure()
        KvmState.log("serviço iniciado como ${if (isMaster) "MESTRE" else "ESCRAVO"} · IP ${Net.localIp()} · tela ${screenW}x${screenH}")
        startInForeground()
        acquireLocks()

        val s = try {
            Net.open()
        } catch (_: Exception) {
            KvmState.setStatus("Porta ${KvmState.PORT} ocupada")
            stopSelf()
            return
        }
        socket = s
        startReceiver(s)
        KvmState.log("UDP aberto na porta ${KvmState.PORT}")

        Shizuku.addBinderReceivedListenerSticky(binderListener)
        Shizuku.addRequestPermissionResultListener(permListener)
        bindPrivileged()
        bg.launch {
            while (isActive) {
                delay(2000)
                if (priv == null) mainHandler.post { bindPrivileged() }
            }
        }
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, null)

        if (isMaster) {
            registerReceiver(unlockReceiver, IntentFilter(Intent.ACTION_USER_PRESENT))
            ui.launch { KvmState.edges.collect { rebuildStrips() } }
            bg.launch {
                while (isActive) {
                    delay(2000)
                    if (remoteActive && SystemClock.elapsedRealtime() - lastPing > 7000) {
                        abortRemote("Escravo parou de responder")
                    }
                }
            }
        } else {
            createFallbackOverlay()
            KvmCursorAccessibilityService.onWindowChangedCallback = { pkg, cls ->
                if (active) {
                    val shortCls = cls.substringAfterLast('.')
                    KvmState.log("janela escrava mudou: $pkg/$shortCls · seta=${if (cursorVisible) "visível" else "oculta"} em (${px.toInt()},${py.toInt()}) · camada=$activeLayerName")
                }
            }
            bg.launch {
                var lastMaintenanceMs = 0L
                while (isActive) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastMaintenanceMs >= 2000L) {
                        lastMaintenanceMs = now
                        measure()
                        Net.hello(Build.MODEL, screenW, screenH)
                        val m = masterAddr
                        if (active && m != null) Net.ping(m)
                    }
                    if (active && cursorVisible && slaveButtons == 0 && (now - lastSlaveInputMs >= IDLE_HIDE_MS)) {
                        hideCursorOnly("inatividade 3.5s")
                    }
                    delay(400)
                }
            }
        }
        KvmState.running.value = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_ABORT) {
            if (isMaster) abortRemote("Mouse recuperado") else deactivate()
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        onDisplaysChanged()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        instance = null
        KvmState.running.value = false
        if (isMaster) {
            runCatching { unregisterReceiver(unlockReceiver) }
            abortRemote("Serviço parado")
        } else {
            KvmCursorAccessibilityService.onWindowChangedCallback = null
            deactivate()
            runCatching {
                priv?.disableAccessibilityOverlay(packageName, KvmCursorAccessibilityService::class.java.name)
            }
        }
        runCatching { priv?.stopRemote() }
        ui.cancel()
        bg.cancel()
        Net.close()
        strips.forEach { runCatching { wm.removeViewImmediate(it) } }
        strips.clear()
        fallbackCursorView?.let { runCatching { wm.removeViewImmediate(it) } }
        fallbackCursorView = null
        fallbackCursorLp = null
        runCatching { getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener) }
        runCatching { cpuLock?.release() }
        runCatching { wifiLock?.release() }
        runCatching { mcastLock?.release() }
        runCatching {
            Shizuku.removeBinderReceivedListener(binderListener)
            Shizuku.removeRequestPermissionResultListener(permListener)
            Shizuku.unbindUserService(userServiceArgs, connection, true)
        }
        super.onDestroy()
    }

    private fun startInForeground() {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Android KVM", NotificationManager.IMPORTANCE_LOW))
        val abort = PendingIntent.getService(
            this, 1, Intent(this, KvmService::class.java).setAction(ACTION_ABORT), PendingIntent.FLAG_IMMUTABLE
        )
        @Suppress("DEPRECATION")
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("Android KVM ativo")
            .setContentText("${if (isMaster) "Mestre" else "Escravo"} · ${Net.localIp()}")
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Recuperar mouse", abort)
            .build()
        startForeground(1, n)
    }

    private fun acquireLocks() {
        val pm = getSystemService(PowerManager::class.java)
        cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kvm:cpu").apply {
            setReferenceCounted(false)
            acquire()
        }
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "kvm:wifi").apply {
            setReferenceCounted(false)
            acquire()
        }
        mcastLock = wifi.createMulticastLock("kvm:mc").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun bindPrivileged() {
        try {
            if (!Shizuku.pingBinder()) {
                KvmState.log("Shizuku não está rodando")
            } else if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                KvmState.log("Shizuku: este app ainda não foi autorizado")
            } else {
                KvmState.log("Shizuku: conectando ao serviço privilegiado…")
                Shizuku.bindUserService(userServiceArgs, connection)
            }
        } catch (t: Throwable) {
            KvmState.log("Shizuku erro: ${t.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun measure(): Boolean {
        val dm = getSystemService(DisplayManager::class.java)
        val activeDisplays = dm.displays.filter { it.state == Display.STATE_ON }.ifEmpty { dm.displays.toList() }
        val primary = activeDisplays.firstOrNull()
        activeDisplayId = primary?.displayId ?: Display.DEFAULT_DISPLAY

        val p = Point()
        if (primary != null) {
            primary.getRealSize(p)
        } else {
            val b = wm.maximumWindowMetrics.bounds
            p.set(b.width(), b.height())
        }

        val sizeChanged = screenW != p.x || screenH != p.y
        if (p.x > 0 && p.y > 0) {
            screenW = p.x
            screenH = p.y
            spanW = p.x.toFloat()
            spanH = p.y.toFloat()
        }
        return sizeChanged
    }

    private fun onDisplaysChanged() {
        if (measure()) {
            if (isMaster) rebuildStrips()
            else if (active && cursorVisible) {
                KvmState.log("tela escrava alterada para ${screenW}x${screenH} (displayId=$activeDisplayId)")
                showCursor(px.coerceIn(0f, spanW), py.coerceIn(0f, spanH), "mudança de tela")
            }
        }
    }

    private fun startReceiver(s: DatagramSocket) {
        thread(name = "kvm-rx", isDaemon = true) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            val buf = ByteArray(256)
            val packet = DatagramPacket(buf, buf.size)
            while (!s.isClosed) {
                try {
                    packet.length = buf.size
                    s.receive(packet)
                    onPacket(ByteBuffer.wrap(buf, 0, packet.length), packet.address)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun onPacket(b: ByteBuffer, from: InetAddress) {
        val type = b.get()
        when (type) {
            Proto.REPORT -> if (!isMaster && active) onReport(b)
            Proto.ENTER -> if (!isMaster) {
                val edge = Edge.entries[b.get().toInt()]
                val ratio = b.getFloat()
                val session = b.getInt()
                val speed = if (b.remaining() >= 1) b.get().toInt() else 0
                val mW = if (b.remaining() >= 8) b.getInt() else 0
                val mH = if (b.remaining() >= 4) b.getInt() else 0
                onEnter(from, edge, ratio, session, speed, mW, mH)
            }
            Proto.LEAVE -> if (!isMaster) deactivate()
            Proto.ACK -> if (isMaster) {
                val sess = b.getInt()
                val sw = if (b.remaining() >= 8) b.getInt() else 0
                val sh = if (b.remaining() >= 4) b.getInt() else 0
                onAck(sess, sw, sh)
            }
            Proto.RETURN -> if (isMaster) {
                val retRatio = if (b.remaining() >= 4) b.getFloat() else -1f
                finishRemote(retRatio)
            }
            Proto.PING -> if (isMaster) lastPing = SystemClock.elapsedRealtime()
            Proto.HELLO -> if (isMaster) {
                val sw = if (b.remaining() >= 8) b.getInt() else 0
                val sh = if (b.remaining() >= 8) b.getInt() else 0
                val name = String(b.array(), b.position(), b.remaining(), Charsets.UTF_8)
                val key = from.hostAddress ?: return
                val label = if (sw > 0 && sh > 0) "$name ($key · ${sw}x${sh})" else "$name ($key)"
                val peer = PeerDevice(label, from, sw, sh)
                KvmState.peers.update { prev ->
                    if (prev[key] != peer) {
                        if (sw > 0 && sh > 0) {
                            KvmState.log("escravo detectado: $name · tela ${sw}x${sh} (mestre ${screenW}x${screenH})")
                        }
                        prev + (key to peer)
                    } else prev
                }
            }
        }
    }

    // ------------------------------------------------------------------ MESTRE

    private fun rebuildStrips() {
        strips.forEach { runCatching { wm.removeViewImmediate(it) } }
        strips.clear()
        val t = (3 * resources.displayMetrics.density).toInt().coerceAtLeast(3)
        val hidden = PointerIcon.getSystemIcon(this, PointerIcon.TYPE_NULL)
        for ((edge, peer) in KvmState.edges.value) {
            val horizontal = edge == Edge.LEFT || edge == Edge.RIGHT
            val v = View(this)
            v.pointerIcon = hidden
            v.setOnHoverListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_HOVER_EXIT -> KvmState.armed = true
                    MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> enterPeer(edge, peer, ev)
                }
                false
            }
            val lp = WindowManager.LayoutParams(
                if (horizontal) t else screenW,
                if (horizontal) screenH else t,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = when (edge) {
                    Edge.LEFT, Edge.TOP -> Gravity.TOP or Gravity.START
                    Edge.RIGHT -> Gravity.TOP or Gravity.END
                    Edge.BOTTOM -> Gravity.BOTTOM or Gravity.START
                }
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fitInsetsTypes = 0
            }
            try {
                wm.addView(v, lp)
                strips += v
                KvmState.log("faixa de borda criada: ${edge.label} → ${peer.name}")
            } catch (t: Throwable) {
                KvmState.log("ERRO ao criar faixa ${edge.label}: ${t.message}")
            }
        }
    }

    private fun enterPeer(edge: Edge, peer: PeerDevice, ev: MotionEvent) {
        if (!KvmState.armed || remotePeer != null) return
        if (priv == null) {
            KvmState.setStatus("Mestre: Shizuku não conectado")
            return
        }
        val horizontal = edge == Edge.LEFT || edge == Edge.RIGHT
        val mCoord = if (horizontal) ev.rawY else ev.rawX
        val mMax = if (horizontal) screenH else screenW
        val ratio = (mCoord / mMax).coerceIn(0f, 1f)
        val latestPeer = KvmState.peers.value[peer.host.hostAddress] ?: peer
        val sMax = if (horizontal) latestPeer.height else latestPeer.width
        val axis = if (horizontal) "Y" else "X"
        if (sMax > 0) {
            val targetCoord = (ratio * sMax).toInt()
            KvmState.log("borda ${edge.label}: Mestre(${screenW}x${screenH}) $axis=${mCoord.toInt()}/$mMax -> Escravo(${latestPeer.width}x${latestPeer.height}) ${axis}_alvo=$targetCoord (razão ${"%.3f".format(ratio)})")
        } else {
            KvmState.log("borda ${edge.label}: Mestre(${screenW}x${screenH}) $axis=${mCoord.toInt()}/$mMax (razão ${"%.3f".format(ratio)})")
        }
        startCrossing(edge, latestPeer, ratio)
    }

    fun simulateEnter(edge: Edge): Boolean {
        val peer = KvmState.edges.value[edge] ?: return false
        KvmState.armed = true
        remotePeer = null
        KvmState.log("TESTE: simulando travessia pela borda ${edge.label}")
        startCrossing(edge, peer, 0.5f)
        return true
    }

    private fun startCrossing(edge: Edge, peer: PeerDevice, ratio: Float) {
        if (priv == null) {
            KvmState.setStatus("Mestre: Shizuku não conectado")
            return
        }
        KvmState.armed = false
        remotePeer = peer
        remoteActive = false
        pendingSession = SystemClock.elapsedRealtime().toInt() or 1
        val mSpeed = runCatching { priv?.pointerSpeed ?: 0 }.getOrDefault(0)
        Net.enter(peer.host, edge, ratio, pendingSession, mSpeed, screenW, screenH)
        KvmState.log("ENTER enviado a ${peer.host.hostAddress} (sessão $pendingSession)")
        val session = pendingSession
        ui.launch {
            delay(1500)
            if (pendingSession == session && remotePeer === peer && !remoteActive) {
                abortRemote("Escravo não respondeu (sem ACK)")
            }
        }
    }

    private fun onAck(session: Int, slaveW: Int = 0, slaveH: Int = 0) {
        if (slaveW > 0 && slaveH > 0) {
            val p0 = remotePeer
            if (p0 != null && (p0.width != slaveW || p0.height != slaveH)) {
                remotePeer = p0.copy(width = slaveW, height = slaveH)
            }
        }
        val p = remotePeer ?: return
        if (remoteActive || session != pendingSession) return
        remoteActive = true
        lastPing = SystemClock.elapsedRealtime()
        KvmState.log("ACK recebido; pedindo a captura do mouse ao Shizuku")
        bg.launch {
            val mode = try {
                priv?.startRemote(p.host.hostAddress ?: "", KvmState.PORT) ?: 0
            } catch (_: Throwable) {
                0
            }
            KvmState.log("startRemote retornou $mode (2=com captura, 1=sem captura, 0=falhou)")
            when (mode) {
                0 -> abortRemote("Mestre: nenhum mouse encontrado ou sem acesso")
                1 -> {
                    grabbed = false
                    KvmState.setStatus("⚠ Sem captura exclusiva: o mouse também mexe no Mestre")
                }
                else -> {
                    grabbed = true
                    KvmState.setStatus("Seta no escravo · captura exclusiva ativa")
                }
            }
        }
    }

    /** O escravo devolveu a seta: libera o mouse físico e acorda a tela do Mestre somente no retorno. */
    private fun finishRemote(retRatio: Float = -1f) {
        val p = remotePeer ?: return
        remotePeer = null
        remoteActive = false
        grabbed = false
        runCatching {
            priv?.stopRemote()
            priv?.wakeScreen()
        }
        if (retRatio in 0f..1f) {
            val edge = KvmState.edges.value.entries.firstOrNull { it.value.host == p.host }?.key
            val horizontal = edge == Edge.LEFT || edge == Edge.RIGHT || edge == null
            val mMax = if (horizontal) screenH else screenW
            val sMax = if (horizontal) p.height else p.width
            val axis = if (horizontal) "Y" else "X"
            val mTarget = (retRatio * mMax).toInt()
            val sOrig = if (sMax > 0) "${(retRatio * sMax).toInt()}/$sMax" else "razão ${"%.3f".format(retRatio)}"
            KvmState.log("retorno ao Mestre: Escravo $axis=$sOrig -> Mestre(${screenW}x${screenH}) ${axis}_alvo=$mTarget/$mMax")
        }
        KvmState.setStatus("Seta de volta no Mestre")
    }

    private fun abortRemote(reason: String) {
        val p = remotePeer ?: return
        remotePeer = null
        remoteActive = false
        grabbed = false
        KvmState.armed = true
        runCatching { priv?.stopRemote() }
        Net.leave(p.host)
        KvmState.setStatus(reason)
    }

    // ------------------------------------------------------------------ ESCRAVO

    private fun resolveCurrentLayerLabel(p: IPrivileged?): String {
        if (KvmCursorAccessibilityService.isReady()) {
            return "ACCESSIBILITY_OVERLAY (acima do painel)"
        }
        val sysOk = runCatching { p?.syncCursor(px, py, false, activeDisplayId) ?: false }.getOrDefault(false)
        if (sysOk) {
            return "SHELL_SYSTEM_OVERLAY"
        }
        return if (Settings.canDrawOverlays(this)) {
            "APP_OVERLAY (atrás do painel)"
        } else {
            "SEM_PERMISSAO_OVERLAY"
        }
    }

    private fun createFallbackOverlay(): OneUiPointerView? {
        fallbackCursorView?.let { existing ->
            if (existing.isAttachedToWindow && fallbackCursorLp != null) return existing
            runCatching { wm.removeViewImmediate(existing) }
            fallbackCursorView = null
            fallbackCursorLp = null
        }
        if (!Settings.canDrawOverlays(this)) return null
        return try {
            val d = resources.displayMetrics.density
            val size = (36f * d).toInt().coerceAtLeast(36)
            val v = OneUiPointerView(this).apply {
                visibility = View.GONE
            }
            val lp = WindowManager.LayoutParams(
                size,
                size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fitInsetsTypes = 0
            }
            wm.addView(v, lp)
            fallbackCursorView = v
            fallbackCursorLp = lp
            v
        } catch (t: Throwable) {
            KvmState.log("ERRO ao criar cursor fallback: ${t.message}")
            null
        }
    }

    private fun syncFallbackCursor(x: Float, y: Float, show: Boolean) {
        fallbackTargetX = x
        fallbackTargetY = y
        fallbackTargetVisible = show
        if (Looper.myLooper() == Looper.getMainLooper()) {
            fallbackDirty.set(false)
            applyFallbackCursorState()
        } else if (fallbackDirty.compareAndSet(false, true)) {
            mainHandler.post {
                fallbackDirty.set(false)
                applyFallbackCursorState()
            }
        }
    }

    private fun applyFallbackCursorState() {
        val show = fallbackTargetVisible && active && cursorVisible && activeLayerName.startsWith("APP_OVERLAY")
        if (!show) {
            val v = fallbackCursorView ?: return
            v.activeCursor = false
            if (v.visibility != View.GONE) {
                v.visibility = View.GONE
            }
            return
        }
        if (!Settings.canDrawOverlays(this)) return
        val v = createFallbackOverlay() ?: return
        val lp = fallbackCursorLp ?: return
        val nx = fallbackTargetX.toInt() - v.hotspotPad
        val ny = fallbackTargetY.toInt() - v.hotspotPad
        val wasHidden = !v.activeCursor || v.visibility != View.VISIBLE
        v.activeCursor = true
        if (v.visibility != View.VISIBLE) {
            v.visibility = View.VISIBLE
        }
        if (lp.x != nx || lp.y != ny || wasHidden) {
            lp.x = nx
            lp.y = ny
            runCatching { wm.updateViewLayout(v, lp) }
        }
        if (wasHidden) {
            v.invalidate()
        }
    }

    private fun showCursor(x: Float, y: Float, reason: String = "") {
        val wasHidden = !cursorVisible
        cursorVisible = true
        val prevLayer = activeLayerName

        val newLayer: String = when {
            KvmCursorAccessibilityService.sync(x, y, true, activeDisplayId) -> {
                runCatching { priv?.syncCursor(x, y, false, activeDisplayId) }
                syncFallbackCursor(0f, 0f, false)
                "ACCESSIBILITY_OVERLAY (acima do painel)"
            }
            runCatching { priv?.syncCursor(x, y, true, activeDisplayId) ?: false }.getOrDefault(false) -> {
                syncFallbackCursor(0f, 0f, false)
                "SHELL_SYSTEM_OVERLAY"
            }
            Settings.canDrawOverlays(this) -> {
                syncFallbackCursor(x, y, true)
                "APP_OVERLAY (atrás do painel)"
            }
            else -> {
                "SEM_PERMISSAO_OVERLAY"
            }
        }
        activeLayerName = newLayer

        if (wasHidden || prevLayer != newLayer || reason.isNotEmpty()) {
            val tag = if (reason.isNotEmpty()) " ($reason)" else ""
            KvmState.log("seta visível$tag: pos=(${x.toInt()},${y.toInt()}) display=$activeDisplayId camada=$newLayer")
        }
    }

    private fun hideCursorOnly(reason: String) {
        if (!cursorVisible) return
        cursorVisible = false
        KvmCursorAccessibilityService.sync(px, py, false, activeDisplayId)
        runCatching { priv?.syncCursor(px, py, false, activeDisplayId) }
        syncFallbackCursor(0f, 0f, false)
        KvmState.log("seta oculta ($reason) em pos=(${px.toInt()},${py.toInt()})")
    }

    private fun onEnter(
        from: InetAddress,
        masterEdge: Edge,
        ratio: Float,
        session: Int,
        masterSpeed: Int = 0,
        masterW: Int = 0,
        masterH: Int = 0
    ) {
        if (session == lastSession) {
            Net.ack(from, session, screenW, screenH)
            return
        }
        val p = priv
        if (p == null) {
            KvmState.setStatus("Escravo: Shizuku não conectado")
            Net.ret(from)
            return
        }

        measure()
        if (masterW > 0 && masterH > 0 && spanW > 0f && spanH > 0f) {
            moveScaleX = (spanW / masterW.toFloat()).coerceIn(0.4f, 2.5f)
            moveScaleY = (spanH / masterH.toFloat()).coerceIn(0.4f, 2.5f)
        } else {
            moveScaleX = 1f
            moveScaleY = 1f
        }
        syncedSpeed = masterSpeed

        val e = masterEdge.opposite
        val startX = when (e) {
            Edge.LEFT -> 2f
            Edge.RIGHT -> (spanW - 2f).coerceAtLeast(0f)
            Edge.TOP, Edge.BOTTOM -> (ratio * spanW).coerceIn(0f, spanW)
        }
        val startY = when (e) {
            Edge.TOP -> 2f
            Edge.BOTTOM -> (spanH - 2f).coerceAtLeast(0f)
            Edge.LEFT, Edge.RIGHT -> (ratio * spanH).coerceIn(0f, spanH)
        }

        lastSession = session
        masterAddr = from
        entry = e
        px = startX
        py = startY
        push = 0f
        slaveButtons = 0
        reportsInSession = 0
        val now = SystemClock.elapsedRealtime()
        enteredAtMs = now
        lastSlaveInputMs = now
        lastMoveLogMs = now
        active = true

        showCursor(px, py, "entrada borda ${e.label}")
        Net.ack(from, session, screenW, screenH)
        KvmState.log("seta direta XY (${screenW}x${screenH}): borda ${e.label} X=${px.toInt()}, Y=${py.toInt()} (razão ${"%.2f".format(ratio)})")
        KvmState.setStatus("Seta do Mestre ativa")

        // Posiciona instantaneamente na coordenada exata (latência zero)
        p.mouseMove(px, py, 0, 0, 0, activeDisplayId)
    }

    private fun onReport(b: ByteBuffer) {
        val buttons = b.get().toInt() and 0xFF
        val dx = b.getShort().toInt()
        val dy = b.getShort().toInt()
        val wheel = b.get().toInt()
        val pan = b.get().toInt()
        val e = entry ?: return
        val now = SystemClock.elapsedRealtime()
        lastSlaveInputMs = now
        slaveButtons = buttons

        val speedMult = (1f + syncedSpeed * 0.08f).coerceIn(0.5f, 1.8f)
        val baseGain = 1.55f * speedMult
        val nx = px + dx * baseGain * moveScaleX
        val ny = py + dy * baseGain * moveScaleY
        val beyond = when (e) {
            Edge.LEFT -> -nx
            Edge.RIGHT -> nx - spanW
            Edge.TOP -> -ny
            Edge.BOTTOM -> ny - spanH
        }
        if (now - enteredAtMs > 100L) {
            push = if (beyond > 0f) push + beyond else 0f
            if (push >= EXIT_PUSH) {
                leaveToMaster()
                return
            }
        }
        px = nx.coerceIn(0f, spanW)
        py = ny.coerceIn(0f, spanH)

        val pkgNow = KvmCursorAccessibilityService.lastWindowPkg
        if (reportsInSession == 0) {
            KvmState.log("1º movimento recebido (dx=$dx, dy=$dy) -> pos=(${px.toInt()},${py.toInt()}) · janela=${pkgNow.ifEmpty { "?" }} · camada=$activeLayerName")
            lastMoveLogMs = now
        } else if (now - lastMoveLogMs >= 1500L) {
            KvmState.log("movendo: pos=(${px.toInt()},${py.toInt()}) pacotes=${reportsInSession + 1} · janela=${pkgNow.ifEmpty { "?" }} · camada=$activeLayerName")
            lastMoveLogMs = now
        }
        reportsInSession++

        if (!cursorVisible) {
            showCursor(px, py, "retomada movimento")
        } else {
            when {
                activeLayerName.startsWith("ACCESSIBILITY_OVERLAY") -> {
                    if (!KvmCursorAccessibilityService.sync(px, py, true, activeDisplayId)) {
                        showCursor(px, py, "troca de camada")
                    }
                }
                activeLayerName == "SHELL_SYSTEM_OVERLAY" -> {
                    runCatching { priv?.syncCursor(px, py, true, activeDisplayId) }
                }
                else -> {
                    if (KvmCursorAccessibilityService.isReady()) {
                        showCursor(px, py, "promovida para acessibilidade")
                    } else {
                        syncFallbackCursor(px, py, true)
                    }
                }
            }
        }

        try {
            priv?.mouseMove(px, py, buttons, wheel, pan, activeDisplayId)
        } catch (_: Throwable) {
        }
    }

    private fun leaveToMaster() {
        val m = masterAddr
        val e = entry ?: return
        val horizontal = e == Edge.LEFT || e == Edge.RIGHT
        val cur = if (horizontal) py else px
        val max = if (horizontal) spanH else spanW
        val retRatio = if (max > 0f) (cur / max).coerceIn(0f, 1f) else -1f
        val axis = if (horizontal) "Y" else "X"
        KvmState.log("saindo do Escravo(${screenW}x${screenH}): $axis=${cur.toInt()}/${max.toInt()} (razão ${"%.3f".format(retRatio)}) · totalPacotes=$reportsInSession")
        deactivate()
        if (m != null) Net.ret(m, retRatio)
    }

    /** Remove a seta da tela escrava imediatamente e apaga toda memória da posição anterior. */
    private fun deactivate() {
        if (!active) return
        active = false
        cursorVisible = false
        slaveButtons = 0
        val exitX = px
        val exitY = py
        entry = null
        px = 0f
        py = 0f
        push = 0f
        KvmCursorAccessibilityService.sync(0f, 0f, false, activeDisplayId)
        runCatching { priv?.syncCursor(0f, 0f, false, activeDisplayId) }
        syncFallbackCursor(0f, 0f, false)
        try {
            priv?.mouseExit(exitX, exitY, activeDisplayId)
        } catch (_: Throwable) {
        }
        KvmState.setStatus("Seta devolvida ao Mestre")
    }
}
