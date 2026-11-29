package com.kvm.mouse

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Intent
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs

class KvmService : Service() {

    companion object {
        const val ACTION_ABORT = "com.kvm.mouse.ABORT"
        private const val CHANNEL = "kvm"
        private const val EXIT_PUSH = 24f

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

    // ---- Escravo ----
    @Volatile private var active = false
    @Volatile private var placing = false
    @Volatile private var enteredAtMs = 0L
    private var entry: Edge? = null
    private var masterAddr: InetAddress? = null
    private var lastSession = 0
    private var px = 0f
    private var py = 0f
    private var push = 0f
    private var reportsInSession = 0
    @Volatile private var spanW = 1080f
    @Volatile private var spanH = 2400f
    private var originalSlaveSpeed: Int? = null
    private var syncedSpeed: Int? = null
    private var moveScaleX = 1f
    private var moveScaleY = 1f

    // Sonda temporária de entrada + faixa de saída visual na borda do escravo
    @Volatile private var probeView: View? = null
    @Volatile private var exitStripView: View? = null
    @Volatile private var probeX = -1f
    @Volatile private var probeY = -1f
    @Volatile private var probeSeq = 0
    private val probeWait = Object()

    // ---- Shizuku ----
    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(packageName, PrivilegedService::class.java.name))
            .daemon(false).processNameSuffix("kvm").debuggable(false).version(56)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val p = IPrivileged.Stub.asInterface(service)
            priv = p
            KvmState.shizuku.value = true
            KvmState.log("Shizuku: serviço privilegiado conectado")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            priv = null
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
            bg.launch {
                while (isActive) {
                    Net.hello(Build.MODEL, screenW, screenH)
                    val m = masterAddr
                    if (active && m != null) Net.ping(m)
                    delay(2000)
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
        if (isMaster) abortRemote("Serviço parado") else deactivate()
        runCatching { priv?.stopRemote() }
        originalSlaveSpeed?.let { orig -> runCatching { priv?.setPointerSpeed(orig) } }
        runCatching { priv?.mouseDestroy() }
        hideProbe()
        hideExitStrip()
        ui.cancel()
        bg.cancel()
        Net.close()
        strips.forEach { runCatching { wm.removeViewImmediate(it) } }
        strips.clear()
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
        val b = wm.maximumWindowMetrics.bounds
        val sizeChanged = screenW != b.width() || screenH != b.height()
        screenW = b.width()
        screenH = b.height()

        val dm = getSystemService(DisplayManager::class.java)
        val list = dm.displays.filter { it.state == Display.STATE_ON }.ifEmpty { dm.displays.toList() }
        var w = 0
        var h = 0
        for (d in list) {
            val p = Point()
            d.getRealSize(p)
            w += p.x
            h = maxOf(h, p.y)
        }
        if (w > 0) {
            spanW = w.toFloat()
            spanH = h.toFloat()
        }
        return sizeChanged
    }

    private fun onDisplaysChanged() {
        if (measure() && isMaster) rebuildStrips()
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
        runCatching { priv?.stopRemote() }
        Net.leave(p.host)
        KvmState.setStatus(reason)
    }

    // ------------------------------------------------------------------ ESCRAVO

    private fun onEnter(from: InetAddress, masterEdge: Edge, ratio: Float, session: Int, masterSpeed: Int = 0, masterW: Int = 0, masterH: Int = 0) {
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
        hideExitStrip()
        runCatching { p.mouseDestroy() }
        val created = try {
            p.mouseCreate()
        } catch (_: Throwable) {
            false
        }
        if (!created) {
            KvmState.setStatus("Escravo: /dev/uhid indisponível")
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
        if (syncedSpeed != masterSpeed) {
            if (originalSlaveSpeed == null) {
                originalSlaveSpeed = runCatching { p.pointerSpeed }.getOrNull()
            }
            runCatching { p.setPointerSpeed(masterSpeed) }
            syncedSpeed = masterSpeed
            KvmState.log("aceleração sincronizada: pointer_speed=$masterSpeed (escala ${"%.2f".format(moveScaleX)}x / ${"%.2f".format(moveScaleY)}y)")
        }

        lastSession = session
        masterAddr = from
        KvmState.log("mouse virtual criado; entrando pela borda ${masterEdge.opposite.label} (razão ${"%.2f".format(ratio)})")
        val e = masterEdge.opposite
        entry = e
        push = 0f
        reportsInSession = 0
        placing = true
        active = true
        Net.ack(from, session, screenW, screenH)
        KvmState.setStatus("Seta do Mestre ativa")

        val (sx, sy, mx, my) = when (e) {
            Edge.LEFT -> listOf(-1, -1, 18, (ratio * screenH / 2.2f).toInt())
            Edge.RIGHT -> listOf(1, -1, -18, (ratio * screenH / 2.2f).toInt())
            Edge.TOP -> listOf(-1, -1, (ratio * screenW / 2.2f).toInt(), 18)
            Edge.BOTTOM -> listOf(-1, 1, (ratio * screenW / 2.2f).toInt(), -18)
        }
        bg.launch {
            try {
                placeCursor(p, e, ratio, sx, sy, mx, my)
            } catch (t: Throwable) {
                KvmState.log("erro ao posicionar a seta: ${t.message}")
            } finally {
                push = 0f
                enteredAtMs = SystemClock.elapsedRealtime()
                placing = false
                if (active) showExitStrip(e)
            }
        }
    }

    private fun placeCursor(p: IPrivileged, e: Edge, ratio: Float, sx: Int, sy: Int, mx: Int, my: Int) {
        val horizontal = e == Edge.LEFT || e == Edge.RIGHT
        val target = if (horizontal) ratio * screenH else ratio * screenW

        if (!showProbe()) {
            KvmState.log("escravo sem permissão de sobrepor apps: altura aproximada")
            p.mousePlace(sx, sy, mx, my)
            px = if (e == Edge.LEFT) 24f else if (e == Edge.RIGHT) (spanW - 24f).coerceAtLeast(0f) else target.coerceIn(0f, spanW)
            py = if (e == Edge.TOP) 24f else if (e == Edge.BOTTOM) (spanH - 24f).coerceAtLeast(0f) else target.coerceIn(0f, spanH)
            return
        }
        try {
            val inwardX = if (e == Edge.LEFT) 20 else if (e == Edge.RIGHT) -20 else 0
            val inwardY = if (e == Edge.TOP) 20 else if (e == Edge.BOTTOM) -20 else 0
            val seq0 = probeSeq
            p.mouseReport(0, inwardX, inwardY, 0, 0)
            if (!waitHover(seq0, 350)) {
                KvmState.log("sem leitura inicial do ponteiro: altura aproximada")
                p.mousePlace(sx, sy, mx, my)
                px = if (e == Edge.LEFT) 24f else if (e == Edge.RIGHT) (spanW - 24f).coerceAtLeast(0f) else target.coerceIn(0f, spanW)
                py = if (e == Edge.TOP) 24f else if (e == Edge.BOTTOM) (spanH - 24f).coerceAtLeast(0f) else target.coerceIn(0f, spanH)
                return
            }

            // Encosta na borda de entrada e puxa ~22px para dentro para não acionar a faixa de saída na entrada
            val slamX = if (e == Edge.LEFT) -1 else if (e == Edge.RIGHT) 1 else 0
            val slamY = if (e == Edge.TOP) -1 else if (e == Edge.BOTTOM) 1 else 0
            val nudgeX = if (e == Edge.LEFT) 18 else if (e == Edge.RIGHT) -18 else 0
            val nudgeY = if (e == Edge.TOP) 18 else if (e == Edge.BOTTOM) -18 else 0
            val seqSlam = probeSeq
            p.mousePlace(slamX, slamY, nudgeX, nudgeY)
            waitHover(seqSlam, 200)
            Thread.sleep(20)

            var gain = 1.4f
            for (i in 0 until 8) {
                val cur = if (horizontal) probeY else probeX
                val err = target - cur
                if (abs(err) <= 3f) break
                val send = (err / gain).toInt().coerceIn(-600, 600)
                if (send == 0) break
                val seq = probeSeq
                if (horizontal) p.mouseReport(0, 0, send, 0, 0) else p.mouseReport(0, send, 0, 0, 0)
                waitHover(seq, 140)
                Thread.sleep(20)
                val moved = (if (horizontal) probeY else probeX) - cur
                if (abs(moved) > 2f) gain = (moved / send).coerceIn(0.3f, 8f)
            }

            val finalX = probeX.coerceIn(0f, spanW)
            val finalY = probeY.coerceIn(0f, spanH)
            px = if (e == Edge.LEFT) 24f else if (e == Edge.RIGHT) (spanW - 24f).coerceAtLeast(0f) else finalX
            py = if (e == Edge.TOP) 24f else if (e == Edge.BOTTOM) (spanH - 24f).coerceAtLeast(0f) else finalY
            val atual = if (horizontal) finalY.toInt() else finalX.toInt()
            KvmState.log("seta posicionada (${screenW}x${screenH}): alvo ${target.toInt()}, atual $atual")
        } finally {
            hideProbe()
        }
    }

    private fun showExitStrip(e: Edge) {
        if (!Settings.canDrawOverlays(this)) return
        mainHandler.post {
            hideExitStripImmediate()
            if (!active || placing) return@post
            val horizontal = e == Edge.LEFT || e == Edge.RIGHT
            val t = (2 * resources.displayMetrics.density).toInt().coerceAtLeast(2)
            val v = View(this)
            v.setOnHoverListener { _, ev ->
                if (active && !placing && SystemClock.elapsedRealtime() - enteredAtMs > 180L) {
                    if (ev.actionMasked == MotionEvent.ACTION_HOVER_ENTER || ev.actionMasked == MotionEvent.ACTION_HOVER_MOVE) {
                        if (horizontal) py = ev.rawY.coerceIn(0f, spanH) else px = ev.rawX.coerceIn(0f, spanW)
                        leaveToMaster()
                    }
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
                gravity = when (e) {
                    Edge.LEFT, Edge.TOP -> Gravity.TOP or Gravity.START
                    Edge.RIGHT -> Gravity.TOP or Gravity.END
                    Edge.BOTTOM -> Gravity.BOTTOM or Gravity.START
                }
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fitInsetsTypes = 0
            }
            try {
                wm.addView(v, lp)
                exitStripView = v
            } catch (_: Throwable) {
            }
        }
    }

    private fun hideExitStripImmediate() {
        val v = exitStripView ?: return
        exitStripView = null
        runCatching { wm.removeViewImmediate(v) }
    }

    private fun hideExitStrip() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            hideExitStripImmediate()
        } else {
            mainHandler.post { hideExitStripImmediate() }
        }
    }

    private fun showProbe(): Boolean {
        if (!Settings.canDrawOverlays(this)) return false
        probeX = -1f
        probeY = -1f
        val latch = CountDownLatch(1)
        var ok = false
        mainHandler.post {
            try {
                val v = View(this)
                v.setOnHoverListener { _, ev ->
                    synchronized(probeWait) {
                        probeX = ev.rawX
                        probeY = ev.rawY
                        probeSeq++
                        probeWait.notifyAll()
                    }
                    false
                }
                val lp = WindowManager.LayoutParams(
                    screenW,
                    screenH,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    fitInsetsTypes = 0
                }
                wm.addView(v, lp)
                probeView = v
                ok = true
            } catch (_: Throwable) {
            } finally {
                latch.countDown()
            }
        }
        latch.await(500, TimeUnit.MILLISECONDS)
        return ok
    }

    private fun hideProbe() {
        val v = probeView ?: return
        probeView = null
        mainHandler.post { runCatching { wm.removeViewImmediate(v) } }
    }

    private fun waitHover(afterSeq: Int, timeoutMs: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        synchronized(probeWait) {
            while (probeSeq == afterSeq && active) {
                val rem = deadline - SystemClock.uptimeMillis()
                if (rem <= 0) return false
                probeWait.wait(rem)
            }
            return probeSeq != afterSeq
        }
    }

    private fun onReport(b: ByteBuffer) {
        val buttons = b.get().toInt() and 0xFF
        val dx = b.getShort().toInt()
        val dy = b.getShort().toInt()
        val wheel = b.get().toInt()
        val pan = b.get().toInt()
        val e = entry ?: return
        if (placing) return
        if (reportsInSession++ == 0) KvmState.log("primeiro movimento recebido (dx=$dx, dy=$dy)")

        val sdx = if (dx != 0) (dx * moveScaleX).toInt().let { if (it == 0) (if (dx > 0) 1 else -1) else it } else 0
        val sdy = if (dy != 0) (dy * moveScaleY).toInt().let { if (it == 0) (if (dy > 0) 1 else -1) else it } else 0
        val trackScale = 1.6f
        val nx = px + sdx * trackScale
        val ny = py + sdy * trackScale
        val beyond = when (e) {
            Edge.LEFT -> -nx
            Edge.RIGHT -> nx - spanW
            Edge.TOP -> -ny
            Edge.BOTTOM -> ny - spanH
        }
        if (SystemClock.elapsedRealtime() - enteredAtMs > 180L) {
            push = if (beyond > 0f) push + beyond else 0f
            if (push >= EXIT_PUSH) {
                leaveToMaster()
                return
            }
        }
        px = nx.coerceIn(0f, spanW)
        py = ny.coerceIn(0f, spanH)
        try {
            priv?.mouseReport(buttons, sdx, sdy, wheel, pan)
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
        KvmState.log("saindo do Escravo(${screenW}x${screenH}): $axis=${cur.toInt()}/${max.toInt()} (razão ${"%.3f".format(retRatio)})")
        deactivate()
        if (m != null) Net.ret(m, retRatio)
    }

    /** Destrói o /dev/uhid imediatamente: a seta some 100% da tela escrava e esquece toda posição anterior. */
    private fun deactivate() {
        if (!active) return
        active = false
        placing = false
        entry = null
        px = 0f
        py = 0f
        push = 0f
        hideExitStrip()
        hideProbe()
        val p = priv
        try {
            p?.mouseReport(0, 0, 0, 0, 0)
            p?.mouseDestroy()
        } catch (_: Throwable) {
        }
        KvmState.setStatus("Seta devolvida ao Mestre")
    }
}
