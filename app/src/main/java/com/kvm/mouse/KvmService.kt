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
import kotlin.math.roundToInt

class KvmService : Service() {

    companion object {
        const val ACTION_ABORT = "com.kvm.mouse.ABORT"
        private const val CHANNEL = "kvm"
        private const val EXIT_PUSH = 28f
        private const val SLAM = 3000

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
    @Volatile private var returnedAtMs = 0L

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

    // Retorno das faixas de borda: posição REAL da seta (mesmo mecanismo no Mestre e no Escravo)
    private val fbLock = Object()
    @Volatile private var fbSeq = 0
    @Volatile private var fbX = -1f
    @Volatile private var fbY = -1f
    @Volatile private var fbInside = false
    @Volatile private var fbHits = 0
    @Volatile private var gainX = 1.6f
    @Volatile private var gainY = 1.6f
    @Volatile private var returning = false
    @Volatile private var stripMode = false
    @Volatile private var slaveStrip: View? = null
    @Volatile private var slaveCover: View? = null
    private val pendLock = Any()
    private var pendDx = 0
    private var pendDy = 0
    private var pendWheel = 0
    private var pendPan = 0
    private var pendButtons = 0
    private var lastButtons = 0
    private var remX = 0f
    private var remY = 0f

    // ---- Shizuku ----
    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(packageName, PrivilegedService::class.java.name))
            .daemon(false).processNameSuffix("kvm").debuggable(false).version(55)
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
        hideSlaveStrip()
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

    // ------------------------------------------------------------------ FAIXAS DE BORDA (posição real da seta)

    private fun fbReset() {
        synchronized(fbLock) {
            fbInside = false
            fbHits = 0
            fbSeq++
            fbLock.notifyAll()
        }
    }

    private fun fbHit(x: Float, y: Float) {
        synchronized(fbLock) {
            fbX = x
            fbY = y
            fbInside = true
            fbHits++
            fbSeq++
            fbLock.notifyAll()
        }
    }

    private fun fbLeave() {
        synchronized(fbLock) {
            fbInside = false
            fbSeq++
            fbLock.notifyAll()
        }
    }

    /** Espera até o próximo evento de hover da faixa (ou até estourar o tempo). */
    private fun fbWait(afterSeq: Int, timeoutMs: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        synchronized(fbLock) {
            while (fbSeq == afterSeq) {
                val rem = deadline - SystemClock.uptimeMillis()
                if (rem <= 0) return false
                fbLock.wait(rem)
            }
            return true
        }
    }

    private fun stripLayout(edge: Edge): WindowManager.LayoutParams {
        val t = (8 * resources.displayMetrics.density).toInt().coerceAtLeast(8)
        val horizontal = edge == Edge.LEFT || edge == Edge.RIGHT
        return WindowManager.LayoutParams(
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
    }

    /**
     * Leva a seta até a borda `edge` e, só andando ao longo da borda, ajusta até `target` (px do eixo da borda).
     * Funciona em malha fechada: cada passo é medido pela faixa de borda, então aceleração e escala do ponteiro
     * não importam. Serve para o Escravo (entrada) e para o Mestre (retorno).
     */
    private fun placeAlongEdge(p: IPrivileged, edge: Edge, target: Float, label: String): Boolean {
        val alongY = edge == Edge.LEFT || edge == Edge.RIGHT
        val dirX = when (edge) { Edge.LEFT -> -1; Edge.RIGHT -> 1; else -> 0 }
        val dirY = when (edge) { Edge.TOP -> -1; Edge.BOTTOM -> 1; else -> 0 }
        val t0 = SystemClock.uptimeMillis()

        // 1) encosta na borda repetindo o empurrão até a faixa enxergar a seta (o aparelho virtual pode demorar a abrir)
        var slams = 0
        while (!fbInside && SystemClock.uptimeMillis() - t0 < 1200L) {
            slams++
            val seq = fbSeq
            p.mouseReport(0, dirX * SLAM, dirY * SLAM, 0, 0)
            fbWait(seq, 40)
        }
        if (!fbInside) {
            KvmState.log("posicionar ($label): a faixa de borda não viu a seta após $slams empurrões")
            return false
        }
        val reachedMs = SystemClock.uptimeMillis() - t0

        // 2) ajuste fino ao longo da borda (só um eixo se mexe, então a seta fica colada na borda)
        var gain = if (alongY) gainY else gainX
        var noFeedback = 0
        var steps = 0
        for (i in 0 until 10) {
            val cur = if (alongY) fbY else fbX
            val err = target - cur
            if (abs(err) <= 2f) break
            var send = (err / gain).roundToInt()
            if (send == 0) send = if (err > 0f) 1 else -1
            send = send.coerceIn(-1500, 1500)
            steps++
            val seq = fbSeq
            if (alongY) p.mouseReport(0, 0, send, 0, 0) else p.mouseReport(0, send, 0, 0, 0)
            if (!fbWait(seq, 150)) {
                noFeedback++
                if (noFeedback >= 4) break
                continue
            }
            Thread.sleep(6)
            val moved = (if (alongY) fbY else fbX) - cur
            if (abs(moved) > 1.5f) gain = (moved / send).coerceIn(0.2f, 12f)
        }
        if (alongY) gainY = gain else gainX = gain
        val finalPos = if (alongY) fbY else fbX
        val ok = abs(target - finalPos) <= 5f
        KvmState.log(
            "posicionar ($label): alvo ${target.toInt()} atual ${finalPos.toInt()} · borda em ${reachedMs}ms, " +
                "$steps ajustes, ${SystemClock.uptimeMillis() - t0}ms no total, ganho ${"%.2f".format(gain)}" +
                if (ok) "" else " · IMPRECISO"
        )
        return ok
    }

    // ------------------------------------------------------------------ MESTRE

    private fun rebuildStrips() {
        strips.forEach { runCatching { wm.removeViewImmediate(it) } }
        strips.clear()
        val hidden = PointerIcon.getSystemIcon(this, PointerIcon.TYPE_NULL)
        for ((edge, peer) in KvmState.edges.value) {
            val v = View(this)
            v.pointerIcon = hidden
            v.setOnHoverListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_HOVER_EXIT -> {
                        fbLeave()
                        if (!returning) KvmState.armed = true
                    }
                    MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                        fbHit(ev.rawX, ev.rawY)
                        enterPeer(edge, peer, ev)
                    }
                }
                false
            }
            try {
                wm.addView(v, stripLayout(edge))
                strips += v
                KvmState.log("faixa de borda criada: ${edge.label} → ${peer.name}")
            } catch (t: Throwable) {
                KvmState.log("ERRO ao criar faixa ${edge.label}: ${t.message}")
            }
        }
    }

    private fun enterPeer(edge: Edge, peer: PeerDevice, ev: MotionEvent) {
        if (!KvmState.armed || remotePeer != null || returning) return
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
        returning = false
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
            if (pendingSession == session && remotePeer === peer && !remoteActive && !returning) {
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
        if (remoteActive || session != pendingSession || returning) return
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

    /**
     * O escravo devolveu a seta. Ainda com o mouse físico preso (a seta do Mestre não anda sozinha), acorda a tela
     * se preciso, coloca a seta do Mestre na MESMA altura em que saiu do escravo e só então libera o mouse.
     */
    private fun finishRemote(retRatio: Float = -1f) {
        val p = remotePeer ?: return
        if (returning) return
        returning = true
        remoteActive = false
        bg.launch {
            try {
                returnToMaster(p, retRatio)
            } catch (t: Throwable) {
                KvmState.log("erro no retorno: ${t.message}")
            } finally {
                runCatching { priv?.mouseDestroy() }
                runCatching { priv?.stopRemote() }
                runCatching { priv?.wakeScreen() }
                grabbed = false
                remotePeer = null
                returning = false
                KvmState.armed = !fbInside
                KvmState.setStatus("Seta de volta no Mestre")
                ui.launch {
                    delay(2500)
                    if (remotePeer == null && !returning && !fbInside) KvmState.armed = true
                }
            }
        }
    }

    private fun returnToMaster(p: PeerDevice, retRatio: Float) {
        val edge = KvmState.edges.value.entries.firstOrNull { it.value.host == p.host }?.key ?: Edge.LEFT
        val pr = priv ?: return
        if (retRatio !in 0f..1f) return
        val horizontalEdge = edge == Edge.LEFT || edge == Edge.RIGHT
        val max = if (horizontalEdge) screenH else screenW
        val sMax = if (horizontalEdge) p.height else p.width
        val axis = if (horizontalEdge) "Y" else "X"
        val target = retRatio * max
        val sOrig = if (sMax > 0) "${(retRatio * sMax).toInt()}/$sMax" else "razão ${"%.3f".format(retRatio)}"
        KvmState.log("retorno ao Mestre: Escravo $axis=$sOrig -> Mestre(${screenW}x${screenH}) ${axis}_alvo=${target.toInt()}/$max")

        // A faixa só enxerga a seta com a tela acesa. Só acorda agora, na volta.
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isInteractive) {
            runCatching { pr.wakeScreen() }
            val t = SystemClock.uptimeMillis()
            while (!pm.isInteractive && SystemClock.uptimeMillis() - t < 800L) Thread.sleep(20)
            Thread.sleep(400)
        }
        val created = runCatching { pr.mouseCreate() }.getOrDefault(false)
        if (!created) {
            KvmState.log("retorno: /dev/uhid indisponível no Mestre; a seta volta onde saiu")
            return
        }
        placeAlongEdge(pr, edge, target, "mestre")
    }

    private fun abortRemote(reason: String) {
        val p = remotePeer ?: return
        remotePeer = null
        remoteActive = false
        returning = false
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
        val e = masterEdge.opposite
        // Cortina (esconde a seta) e faixa de borda já prontas ANTES de o mouse virtual existir
        fbReset()
        val hasStrip = showSlaveStrip(e)
        // Garante dispositivo UHID limpo (sem posição residual de sessões antigas)
        runCatching { p.mouseDestroy() }
        val created = try {
            p.mouseCreate()
        } catch (_: Throwable) {
            false
        }
        if (!created) {
            hideSlaveStrip()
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
        entry = e
        push = 0f
        reportsInSession = 0
        remX = 0f
        remY = 0f
        lastButtons = 0
        stripMode = false
        synchronized(pendLock) {
            pendDx = 0; pendDy = 0; pendWheel = 0; pendPan = 0; pendButtons = 0
            placing = true
        }
        active = true
        Net.ack(from, session, screenW, screenH)
        KvmState.setStatus("Seta do Mestre ativa")

        val (sx, sy, mx, my) = when (e) {
            Edge.LEFT -> listOf(-1, -1, 0, (ratio * screenH / 2.2f).toInt())
            Edge.RIGHT -> listOf(1, -1, 0, (ratio * screenH / 2.2f).toInt())
            Edge.TOP -> listOf(-1, -1, (ratio * screenW / 2.2f).toInt(), 0)
            Edge.BOTTOM -> listOf(-1, 1, (ratio * screenW / 2.2f).toInt(), 0)
        }
        bg.launch {
            try {
                placeSlave(p, e, ratio, sx, sy, mx, my, hasStrip)
            } catch (t: Throwable) {
                KvmState.log("erro ao posicionar a seta: ${t.message}")
            } finally {
                push = 0f
                enteredAtMs = SystemClock.elapsedRealtime()
                synchronized(pendLock) {
                    placing = false
                    val d = intArrayOf(pendDx, pendDy, pendWheel, pendPan)
                    val b = pendButtons
                    pendDx = 0; pendDy = 0; pendWheel = 0; pendPan = 0
                    if (active && (d[0] != 0 || d[1] != 0 || d[2] != 0 || d[3] != 0 || b != lastButtons)) {
                        applyMove(b, d[0], d[1], d[2], d[3])
                    }
                }
            }
        }
    }

    private fun placeSlave(p: IPrivileged, e: Edge, ratio: Float, sx: Int, sy: Int, mx: Int, my: Int, hasStrip: Boolean) {
        val horizontalEdge = e == Edge.LEFT || e == Edge.RIGHT
        val max = if (horizontalEdge) screenH else screenW
        val target = ratio * max
        if (hasStrip) {
            placeAlongEdge(p, e, target, "escravo")
        } else {
            KvmState.log("escravo sem permissão de sobrepor apps: altura aproximada")
        }
        stripMode = hasStrip && fbHits > 0
        if (!stripMode) {
            hideSlaveStrip()
            KvmState.log("sem leitura da seta no escravo: usando posicionamento aproximado")
            p.mousePlace(sx, sy, mx, my)
            px = if (e == Edge.LEFT) 0f else if (e == Edge.RIGHT) spanW else target.coerceIn(0f, spanW)
            py = if (e == Edge.TOP) 0f else if (e == Edge.BOTTOM) spanH else target.coerceIn(0f, spanH)
        }
        revealSlaveCursor()
    }

    /** Posição final alcançada: tira a cortina e deixa a seta aparecer já no lugar certo. */
    private fun revealSlaveCursor() {
        val c = slaveCover
        slaveCover = null
        val st = slaveStrip
        mainHandler.post {
            if (c != null) runCatching { wm.removeViewImmediate(c) }
            runCatching { st?.pointerIcon = null }
        }
    }

    private fun showSlaveStrip(e: Edge): Boolean {
        if (!Settings.canDrawOverlays(this)) return false
        hideSlaveStrip()
        val latch = CountDownLatch(1)
        var ok = false
        mainHandler.post {
            try {
                val hiddenIcon = PointerIcon.getSystemIcon(this, PointerIcon.TYPE_NULL)
                val cover = View(this)
                cover.pointerIcon = hiddenIcon
                val clp = WindowManager.LayoutParams(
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
                wm.addView(cover, clp)
                slaveCover = cover
                val v = View(this)
                v.pointerIcon = hiddenIcon
                v.setOnHoverListener { _, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_HOVER_EXIT -> fbLeave()
                        MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> fbHit(ev.rawX, ev.rawY)
                    }
                    false
                }
                wm.addView(v, stripLayout(e))
                slaveStrip = v
                ok = true
            } catch (_: Throwable) {
            } finally {
                latch.countDown()
            }
        }
        latch.await(500, TimeUnit.MILLISECONDS)
        return ok
    }

    private fun hideSlaveStrip() {
        val v = slaveStrip
        val c = slaveCover
        slaveStrip = null
        slaveCover = null
        if (v == null && c == null) return
        mainHandler.post {
            if (c != null) runCatching { wm.removeViewImmediate(c) }
            if (v != null) runCatching { wm.removeViewImmediate(v) }
        }
    }

    private fun onReport(b: ByteBuffer) {
        val buttons = b.get().toInt() and 0xFF
        val dx = b.getShort().toInt()
        val dy = b.getShort().toInt()
        val wheel = b.get().toInt()
        val pan = b.get().toInt()
        if (entry == null) return
        // Durante o posicionamento nada se perde: o movimento fica acumulado e é aplicado logo depois.
        synchronized(pendLock) {
            if (placing) {
                pendDx += dx
                pendDy += dy
                pendWheel += wheel
                pendPan += pan
                pendButtons = buttons
                return
            }
        }
        applyMove(buttons, dx, dy, wheel, pan)
    }

    @Synchronized
    private fun applyMove(buttons: Int, dx: Int, dy: Int, wheel: Int, pan: Int) {
        val e = entry ?: return
        if (!active) return
        if (reportsInSession++ == 0) KvmState.log("primeiro movimento recebido (dx=$dx, dy=$dy)")

        // Escala proporcional SEM perder as frações (antes cada passo era truncado e a seta distorcia)
        remX += dx * moveScaleX
        remY += dy * moveScaleY
        val sdx = remX.toInt()
        val sdy = remY.toInt()
        remX -= sdx
        remY -= sdy

        val now = SystemClock.elapsedRealtime()
        if (stripMode) {
            // A seta só sai quando está de fato na faixa da borda e o mouse continua empurrando para fora.
            val outward = when (e) {
                Edge.RIGHT -> dx * moveScaleX
                Edge.LEFT -> -dx * moveScaleX
                Edge.BOTTOM -> dy * moveScaleY
                Edge.TOP -> -dy * moveScaleY
            }
            if (now - enteredAtMs > 120L) {
                if (outward > 0f && fbInside) {
                    push += outward
                    if (push >= EXIT_PUSH) {
                        leaveToMaster()
                        return
                    }
                } else if (outward < 0f) {
                    push = 0f
                }
            }
        } else {
            // Plano B (sem faixa de borda): estimativa por soma dos movimentos
            val trackScale = 1.85f
            val nx = px + sdx * trackScale
            val ny = py + sdy * trackScale
            val beyond = when (e) {
                Edge.LEFT -> -nx
                Edge.RIGHT -> nx - spanW
                Edge.TOP -> -ny
                Edge.BOTTOM -> ny - spanH
            }
            if (now - enteredAtMs > 120L) {
                push = if (beyond > 0f) push + beyond else 0f
                if (push >= 32f) {
                    leaveToMaster()
                    return
                }
            }
            px = nx.coerceIn(0f, spanW)
            py = ny.coerceIn(0f, spanH)
        }
        if (sdx == 0 && sdy == 0 && wheel == 0 && pan == 0 && buttons == lastButtons) return
        lastButtons = buttons
        try {
            priv?.mouseReport(buttons, sdx, sdy, wheel, pan)
        } catch (_: Throwable) {
        }
    }

    private fun leaveToMaster() {
        val m = masterAddr
        val e = entry
        val horizontal = e == Edge.LEFT || e == Edge.RIGHT
        val cur = if (stripMode && fbHits > 0) (if (horizontal) fbY else fbX) else (if (horizontal) py else px)
        val max = if (horizontal) spanH else spanW
        val retRatio = if (max > 0f) (cur / max).coerceIn(0f, 1f) else -1f
        val axis = if (horizontal) "Y" else "X"
        KvmState.log("saindo do Escravo(${screenW}x${screenH}): $axis=${cur.toInt()}/${max.toInt()} (razão ${"%.3f".format(retRatio)})${if (stripMode) " · medido" else " · estimado"}")
        deactivate()
        if (m != null) Net.ret(m, retRatio)
    }

    /** Destrói o /dev/uhid imediatamente: a seta some 100% da tela escrava e esquece toda posição anterior. */
    private fun deactivate() {
        if (!active) return
        active = false
        entry = null
        px = 0f
        py = 0f
        push = 0f
        remX = 0f
        remY = 0f
        lastButtons = 0
        stripMode = false
        synchronized(pendLock) {
            placing = false
            pendDx = 0; pendDy = 0; pendWheel = 0; pendPan = 0; pendButtons = 0
        }
        hideSlaveStrip()
        val p = priv
        try {
            p?.mouseReport(0, 0, 0, 0, 0)
            p?.mouseDestroy()
        } catch (_: Throwable) {
        }
        KvmState.setStatus("Seta devolvida ao Mestre")
    }
}
