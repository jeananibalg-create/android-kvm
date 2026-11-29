package com.kvm.mouse

import android.content.ComponentName
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import java.io.File
import java.io.FileDescriptor
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.system.exitProcess

private const val EV_SYN = 0
private const val EV_KEY = 1
private const val EV_REL = 2
private const val SYN_REPORT = 0
private const val REL_X = 0
private const val REL_Y = 1
private const val REL_HWHEEL = 6
private const val REL_WHEEL = 8
private const val BTN_LEFT = 0x110
private const val BTN_RIGHT = 0x111
private const val BTN_MIDDLE = 0x112
private const val BTN_SIDE = 0x113
private const val BTN_EXTRA = 0x114

private val NAME_RE = Regex("N: Name=\"(.*)\"")
private val HANDLERS_RE = Regex("H: Handlers=(.*)")
private val EVENT_RE = Regex("event(\\d+)")
private val REL_RE = Regex("B: REL=([0-9a-fA-F ]+)")
private val KEY_RE = Regex("B: KEY=([0-9a-fA-F ]+)")

private class InputNode(val path: String, val name: String, val rel: Set<Int>, val key: Set<Int>)

private val GE_PATH_RE = Regex("(/dev/input/event\\d+)")
private val GE_NAME_RE = Regex("name:\\s+\"(.*)\"")
private val GE_HEADER_RE = Regex("^\\s+(\\w+) \\((\\w+)\\):(.*)$")
private val GE_CONT_RE = Regex("^[\\s0-9a-fA-F]+$")

private fun hexTokens(s: String): List<Int> = s.trim().split(Regex("\\s+")).mapNotNull { it.toIntOrNull(16) }

private fun exec(vararg cmd: String): String {
    val proc = ProcessBuilder(*cmd).redirectErrorStream(true).start()
    val text = proc.inputStream.bufferedReader().readText()
    proc.waitFor()
    return text
}

private fun listInputNodes(): List<InputNode> {
    val out = ArrayList<InputNode>()
    val text = exec("/system/bin/getevent", "-p")
    for (block in text.split("add device ").drop(1)) {
        val path = GE_PATH_RE.find(block)?.groupValues?.get(1) ?: continue
        val name = GE_NAME_RE.find(block)?.groupValues?.get(1) ?: ""
        val rel = HashSet<Int>()
        val key = HashSet<Int>()
        var cur: MutableSet<Int>? = null
        for (line in block.lines()) {
            val h = GE_HEADER_RE.find(line)
            if (h != null) {
                cur = when (h.groupValues[1]) {
                    "REL" -> rel
                    "KEY" -> key
                    else -> null
                }
                cur?.addAll(hexTokens(h.groupValues[3]))
            } else if (cur != null && GE_CONT_RE.matches(line)) {
                cur.addAll(hexTokens(line))
            } else {
                cur = null
            }
        }
        out += InputNode(path, name, rel, key)
    }
    return out
}

private fun bitSet(mask: String?, bit: Int, wordBits: Int): Boolean {
    val words = mask?.trim()?.split(Regex("\\s+")) ?: return false
    val idx = words.size - 1 - bit / wordBits
    if (idx < 0) return false
    val w = words[idx].toULongOrNull(16) ?: return false
    return ((w shr (bit % wordBits)) and 1UL) == 1UL
}

private object Evdev {
    private const val EVIOCGRAB = 0x40044590
    private val os: Any? = runCatching {
        Class.forName("libcore.io.Libcore").getField("os").get(null)
    }.getOrNull()

    fun grab(fd: FileDescriptor): String? {
        val o = os ?: return "Libcore.os inacessível"
        return try {
            o.javaClass.getMethod("ioctlInt", FileDescriptor::class.java, Int::class.javaPrimitiveType)
                .invoke(o, fd, EVIOCGRAB)
            null
        } catch (t: Throwable) {
            (t.cause ?: t).toString()
        }
    }
}

private fun resolveInjector(): (InputEvent) -> Unit {
    var last: Throwable? = null
    for (name in listOf("android.hardware.input.InputManagerGlobal", "android.hardware.input.InputManager")) {
        try {
            val cls = Class.forName(name)
            val instance = cls.getMethod("getInstance").invoke(null)
            val method = cls.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            return { event -> method.invoke(instance, event, 0) }
        } catch (t: Throwable) {
            last = t
        }
    }
    throw IllegalStateException("InputManager indisponível", last)
}

/** Ponteiro visual Samsung One UI / Material com cantos suaves e cauda compacta. */
class OneUiPointerView(context: Context) : View(context) {
    private val d = context.resources.displayMetrics.density
    val hotspotPad = (6f * d).toInt().coerceAtLeast(6)

    @Volatile var activeCursor = false

    private val arrow = Path().apply {
        moveTo(0.15f * d, 2.4f * d)
        quadTo(0.1f * d, 0.1f * d, 2.15f * d, 1.45f * d)
        lineTo(13.6f * d, 10.6f * d)
        quadTo(15.2f * d, 11.9f * d, 13.15f * d, 12.45f * d)
        lineTo(9.35f * d, 13.45f * d)
        quadTo(8.3f * d, 13.75f * d, 8.85f * d, 14.7f * d)
        lineTo(10.75f * d, 18.0f * d)
        quadTo(11.45f * d, 19.2f * d, 10.15f * d, 19.8f * d)
        lineTo(9.1f * d, 20.3f * d)
        quadTo(7.8f * d, 20.9f * d, 7.15f * d, 19.65f * d)
        lineTo(5.35f * d, 16.15f * d)
        quadTo(4.85f * d, 15.15f * d, 3.95f * d, 15.95f * d)
        lineTo(1.85f * d, 17.8f * d)
        quadTo(0.1f * d, 19.35f * d, 0.15f * d, 17.1f * d)
        close()
    }

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(72, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(28, 28, 30)
        style = Paint.Style.STROKE
        strokeWidth = 1.55f * d
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        if (!activeCursor) return
        val pad = hotspotPad.toFloat()

        canvas.save()
        canvas.translate(pad + 1.0f * d, pad + 1.7f * d)
        canvas.drawPath(arrow, shadowPaint)
        canvas.restore()

        canvas.save()
        canvas.translate(pad, pad)
        canvas.drawPath(arrow, fillPaint)
        canvas.drawPath(arrow, strokePaint)
        canvas.restore()
    }
}

class PrivilegedService : IPrivileged.Stub() {

    private val inject: (InputEvent) -> Unit by lazy { resolveInjector() }

    override fun wakeScreen() {
        try {
            val now = SystemClock.uptimeMillis()
            for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                inject(KeyEvent(now, now, action, KeyEvent.KEYCODE_WAKEUP, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
            }
        } catch (_: Throwable) {
        }
    }

    override fun ensureAccessibilityOverlay(pkgName: String, className: String): String {
        return try {
            val full = "$pkgName/$className"
            val short = "$pkgName/.${className.substringAfterLast('.')}"
            val cur = exec("/system/bin/settings", "get", "secure", "enabled_accessibility_services").trim()
            val list = if (cur.isEmpty() || cur == "null") {
                mutableListOf()
            } else {
                cur.split(':').filter { it.isNotBlank() }.toMutableList()
            }
            val already = list.any {
                val cn = ComponentName.unflattenFromString(it)
                (cn != null && cn.packageName == pkgName && cn.className == className) || it == full || it == short
            }
            if (!already) {
                list.add(full)
                exec("/system/bin/settings", "put", "secure", "enabled_accessibility_services", list.joinToString(":"))
            }
            exec("/system/bin/settings", "put", "secure", "accessibility_enabled", "1")
            val verify = exec("/system/bin/settings", "get", "secure", "enabled_accessibility_services").trim()
            if (verify.contains(pkgName)) "OK" else "FALHA_SETTINGS ($verify)"
        } catch (t: Throwable) {
            "ERRO (${t.javaClass.simpleName}: ${t.message})"
        }
    }

    override fun disableAccessibilityOverlay(pkgName: String, className: String) {
        try {
            val full = "$pkgName/$className"
            val short = "$pkgName/.${className.substringAfterLast('.')}"
            val cur = exec("/system/bin/settings", "get", "secure", "enabled_accessibility_services").trim()
            if (cur.isEmpty() || cur == "null") return
            val filtered = cur.split(':').filter { entry ->
                if (entry.isBlank()) return@filter false
                val cn = ComponentName.unflattenFromString(entry)
                val match = (cn != null && cn.packageName == pkgName && cn.className == className) || entry == full || entry == short
                !match
            }
            exec("/system/bin/settings", "put", "secure", "enabled_accessibility_services", filtered.joinToString(":"))
        } catch (_: Throwable) {
        }
    }

    // =====================================================================
    // OVERLAY SECUNDÁRIO DO SHELL (fallback se AccessibilityService ainda não conectou)
    // =====================================================================

    private val cursorThread = HandlerThread("kvm-sys-cursor").apply { start() }
    private val cursorHandler = Handler(cursorThread.looper)
    private val sysDirty = AtomicBoolean(false)
    @Volatile private var sysTargetX = 0f
    @Volatile private var sysTargetY = 0f
    @Volatile private var sysTargetVisible = false
    @Volatile private var sysTargetDisplayId = Display.DEFAULT_DISPLAY
    @Volatile private var sysOverlayFailed = false
    @Volatile private var sysOverlayReady = false
    @Volatile private var sysOverlayType = 0
    @Volatile private var sysOverlayError: String? = null

    private var sysWm: WindowManager? = null
    private var sysView: OneUiPointerView? = null
    private var sysLp: WindowManager.LayoutParams? = null
    private var sysAttachedDisplayId = -1

    private fun obtainShellBaseContext(): Context {
        val atClass = Class.forName("android.app.ActivityThread")
        val at = runCatching { atClass.getMethod("currentActivityThread").invoke(null) }.getOrNull()
            ?: atClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val sysCtx = atClass.getMethod("getSystemContext").invoke(at) as Context
        return sysCtx.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY)
    }

    private fun ensureSystemCursorOnThread(displayId: Int): Boolean {
        if (sysOverlayFailed) return false
        val existing = sysView
        if (existing != null && existing.isAttachedToWindow && sysLp != null && sysWm != null && sysAttachedDisplayId == displayId) {
            sysOverlayReady = true
            return true
        }
        removeSystemCursorOnThread()
        val baseShellCtx = try {
            obtainShellBaseContext()
        } catch (t: Throwable) {
            sysOverlayError = "contexto shell: ${t.javaClass.simpleName}: ${t.message}"
            sysOverlayFailed = true
            return false
        }
        val dispCtx = if (displayId > 0) {
            val dm = baseShellCtx.getSystemService(DisplayManager::class.java)
            val disp = dm?.getDisplay(displayId)
            if (disp != null) baseShellCtx.createDisplayContext(disp) else baseShellCtx
        } else {
            baseShellCtx
        }

        val d = dispCtx.resources.displayMetrics.density
        val size = (36f * d).toInt().coerceAtLeast(36)
        val candidateTypes = intArrayOf(2015, 2018, 2026, 2027, 2006)
        var lastErr: Throwable? = null

        for (winType in candidateTypes) {
            val targetCtx = if (Build.VERSION.SDK_INT >= 30) {
                runCatching { dispCtx.createWindowContext(winType, null) }.getOrDefault(dispCtx)
            } else {
                dispCtx
            }
            val wm = targetCtx.getSystemService(WindowManager::class.java) ?: continue
            try {
                val v = OneUiPointerView(targetCtx).apply {
                    visibility = View.GONE
                }
                val lp = WindowManager.LayoutParams(
                    size,
                    size,
                    winType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    packageName = "com.android.shell"
                    gravity = Gravity.TOP or Gravity.START
                    x = 0
                    y = 0
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    fitInsetsTypes = 0
                }
                wm.addView(v, lp)
                sysWm = wm
                sysView = v
                sysLp = lp
                sysAttachedDisplayId = displayId
                sysOverlayType = winType
                sysOverlayError = null
                sysOverlayReady = true
                return true
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        sysOverlayError = "addView: ${lastErr?.javaClass?.simpleName}: ${lastErr?.message}"
        sysOverlayFailed = true
        sysOverlayReady = false
        return false
    }

    private fun removeSystemCursorOnThread() {
        val v = sysView
        val wm = sysWm
        if (v != null && wm != null) {
            runCatching { wm.removeViewImmediate(v) }
        }
        sysView = null
        sysLp = null
        sysWm = null
        sysAttachedDisplayId = -1
        sysOverlayReady = false
    }

    private fun applySystemCursorOnThread() {
        val show = sysTargetVisible
        val dispId = sysTargetDisplayId
        if (!sysOverlayReady && !sysOverlayFailed) {
            ensureSystemCursorOnThread(dispId)
        }
        if (!show) {
            val v = sysView ?: return
            v.activeCursor = false
            if (v.visibility != View.GONE) {
                v.visibility = View.GONE
            }
            return
        }
        if (!ensureSystemCursorOnThread(dispId)) return
        val v = sysView ?: return
        val lp = sysLp ?: return
        val wm = sysWm ?: return
        val nx = sysTargetX.toInt() - v.hotspotPad
        val ny = sysTargetY.toInt() - v.hotspotPad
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

    private fun scheduleSystemCursor(x: Float, y: Float, visible: Boolean, displayId: Int) {
        if (sysOverlayFailed) return
        sysTargetX = x
        sysTargetY = y
        sysTargetVisible = visible
        sysTargetDisplayId = displayId
        if (sysDirty.compareAndSet(false, true)) {
            cursorHandler.post {
                sysDirty.set(false)
                applySystemCursorOnThread()
            }
        }
    }

    override fun syncCursor(x: Float, y: Float, visible: Boolean, displayId: Int): Boolean {
        if (sysOverlayFailed) return false
        sysTargetX = x
        sysTargetY = y
        sysTargetVisible = visible
        sysTargetDisplayId = displayId
        if (!sysOverlayReady) {
            val latch = CountDownLatch(1)
            cursorHandler.post {
                sysDirty.set(false)
                applySystemCursorOnThread()
                latch.countDown()
            }
            runCatching { latch.await(150, TimeUnit.MILLISECONDS) }
            return sysOverlayReady
        }
        scheduleSystemCursor(x, y, visible, displayId)
        return sysOverlayReady
    }

    // =====================================================================
    // MESTRE: lê o mouse físico direto do kernel, prende (EVIOCGRAB) e envia por UDP
    // =====================================================================

    private class Session {
        @Volatile var alive = true
    }

    private val remoteLock = Any()
    private var session: Session? = null
    private var sock: DatagramSocket? = null
    private val readers = mutableListOf<Thread>()
    @Volatile private var buttons = 0

    override fun startRemote(host: String, port: Int): Int = synchronized(remoteLock) { startLocked(host, port) }

    override fun stopRemote() {
        synchronized(remoteLock) { stopLocked() }
    }

    private fun startLocked(host: String, port: Int): Int {
        stopLocked()
        val addr = try {
            InetAddress.getByName(host)
        } catch (_: Throwable) {
            return 0
        }
        val s = try {
            DatagramSocket()
        } catch (_: Throwable) {
            return 0
        }
        runCatching { s.trafficClass = 0x10 }
        val sess = Session()
        var opened = 0
        var grabbed = 0
        buttons = 0
        for (path in findMouseNodes()) {
            val fd = try {
                Os.open(path, OsConstants.O_RDONLY, 0)
            } catch (_: Throwable) {
                continue
            }
            if (Evdev.grab(fd) == null) grabbed++
            opened++
            readers += thread(name = "kvm-evdev", isDaemon = true) { readLoop(fd, sess, s, addr, port) }
        }
        if (opened == 0) {
            runCatching { s.close() }
            return 0
        }
        session = sess
        sock = s
        return if (grabbed > 0) 2 else 1
    }

    private fun stopLocked() {
        session?.alive = false
        readers.forEach { runCatching { it.join(500) } }
        readers.clear()
        session = null
        runCatching { sock?.close() }
        sock = null
        buttons = 0
    }

    private fun findMouseNodes(): List<String> {
        val nodes = runCatching { listInputNodes() }.getOrDefault(emptyList())
            .filter { !it.name.contains("Multi Control") && 0 in it.rel && 1 in it.rel }
        if (nodes.isEmpty()) return findMouseNodesProc()
        val strict = nodes.filter { BTN_LEFT in it.key }
        return strict.ifEmpty { nodes }.map { it.path }
    }

    private fun findMouseNodesProc(): List<String> {
        val strict = mutableListOf<String>()
        val loose = mutableListOf<String>()
        val text = try {
            File("/proc/bus/input/devices").readText()
        } catch (_: Throwable) {
            return strict
        }
        val word = if (Process.is64Bit()) 64 else 32
        for (block in text.split("\n\n")) {
            val name = NAME_RE.find(block)?.groupValues?.get(1) ?: ""
            if (name.contains("Multi Control")) continue
            val handlers = HANDLERS_RE.find(block)?.groupValues?.get(1) ?: continue
            val event = EVENT_RE.find(handlers)?.groupValues?.get(1) ?: continue
            val rel = REL_RE.find(block)?.groupValues?.get(1)
            if (!bitSet(rel, REL_X, word) || !bitSet(rel, REL_Y, word)) continue
            val path = "/dev/input/event$event"
            val key = KEY_RE.find(block)?.groupValues?.get(1)
            if (bitSet(key, BTN_LEFT, word)) strict += path else loose += path
        }
        return strict.ifEmpty { loose }
    }

    private fun readLoop(fd: FileDescriptor, sess: Session, s: DatagramSocket, addr: InetAddress, port: Int) {
        val evSize = if (Process.is64Bit()) 24 else 16
        val buf = ByteArray(evSize * 64)
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.nativeOrder())
        val pfd = arrayOf(StructPollfd().also {
            it.fd = fd
            it.events = OsConstants.POLLIN.toShort()
        })
        var dx = 0
        var dy = 0
        var wheel = 0
        var pan = 0
        var changed = false
        try {
            while (sess.alive) {
                val ready = try {
                    Os.poll(pfd, 100)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR) continue else break
                }
                if (ready <= 0) continue
                val n = try {
                    Os.read(fd, buf, 0, buf.size)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR || e.errno == OsConstants.EAGAIN) continue else break
                }
                if (n <= 0) break
                var off = 0
                while (off + evSize <= n) {
                    val t = off + evSize - 8
                    val type = bb.getShort(t).toInt() and 0xFFFF
                    val code = bb.getShort(t + 2).toInt() and 0xFFFF
                    val value = bb.getInt(t + 4)
                    off += evSize
                    when (type) {
                        EV_REL -> when (code) {
                            REL_X -> dx += value
                            REL_Y -> dy += value
                            REL_WHEEL -> wheel += value
                            REL_HWHEEL -> pan += value
                        }
                        EV_KEY -> {
                            val bit = when (code) {
                                BTN_LEFT -> 1
                                BTN_RIGHT -> 2
                                BTN_MIDDLE -> 4
                                BTN_SIDE -> 8
                                BTN_EXTRA -> 16
                                else -> 0
                            }
                            if (bit != 0) {
                                buttons = if (value != 0) buttons or bit else buttons and bit.inv()
                                changed = true
                            }
                        }
                        EV_SYN -> if (code == SYN_REPORT && (changed || dx != 0 || dy != 0 || wheel != 0 || pan != 0)) {
                            sendReport(s, addr, port, dx, dy, wheel, pan)
                            if (changed) sendReport(s, addr, port, 0, 0, 0, 0)
                            dx = 0
                            dy = 0
                            wheel = 0
                            pan = 0
                            changed = false
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { Os.close(fd) }
        }
    }

    private fun sendReport(s: DatagramSocket, addr: InetAddress, port: Int, dx: Int, dy: Int, wheel: Int, pan: Int) {
        val b = ByteBuffer.allocate(8)
        b.put(Proto.REPORT)
        b.put(buttons.toByte())
        b.putShort(dx.coerceIn(-32767, 32767).toShort())
        b.putShort(dy.coerceIn(-32767, 32767).toShort())
        b.put(wheel.coerceIn(-127, 127).toByte())
        b.put(pan.coerceIn(-127, 127).toByte())
        try {
            s.send(DatagramPacket(b.array(), 8, addr, port))
        } catch (_: Throwable) {
        }
    }

    // =====================================================================
    // ESCRAVO: posicionamento direto em coordenadas (X, Y) com latência zero
    // =====================================================================

    private val injectLock = Any()
    private var prevButtons = 0
    private var downTime = 0L

    private fun mapButtons(b: Int): Int {
        var out = 0
        if ((b and 1) != 0) out = out or MotionEvent.BUTTON_PRIMARY
        if ((b and 2) != 0) out = out or MotionEvent.BUTTON_SECONDARY
        if ((b and 4) != 0) out = out or MotionEvent.BUTTON_TERTIARY
        if ((b and 8) != 0) out = out or MotionEvent.BUTTON_BACK
        if ((b and 16) != 0) out = out or MotionEvent.BUTTON_FORWARD
        return out
    }

    private fun sendMouseEvent(
        downTs: Long,
        eventTs: Long,
        action: Int,
        x: Float,
        y: Float,
        buttonState: Int,
        actionButton: Int,
        vScroll: Float,
        hScroll: Float,
        displayId: Int
    ) {
        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = if (buttonState != 0) 1f else 0f
            size = 1f
            if (vScroll != 0f) setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll)
            if (hScroll != 0f) setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll)
        })
        val ev = MotionEvent.obtain(
            downTs,
            eventTs,
            action,
            1,
            props,
            coords,
            0,
            buttonState,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_MOUSE,
            0
        )
        if (actionButton != 0) {
            runCatching {
                MotionEvent::class.java.getMethod("setActionButton", Int::class.javaPrimitiveType)
                    .invoke(ev, actionButton)
            }
        }
        if (displayId > 0) {
            runCatching {
                MotionEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
                    .invoke(ev, displayId)
            }
        }
        inject(ev)
        ev.recycle()
    }

    override fun mouseMove(x: Float, y: Float, buttons: Int, wheel: Int, pan: Int, displayId: Int) {
        synchronized(injectLock) {
            try {
                val now = SystemClock.uptimeMillis()
                val prev = prevButtons
                val added = buttons and prev.inv()
                val removed = prev and buttons.inv()
                val mapped = mapButtons(buttons)

                when {
                    prev == 0 && buttons != 0 -> {
                        downTime = now
                        sendMouseEvent(now, now, MotionEvent.ACTION_HOVER_EXIT, x, y, 0, 0, 0f, 0f, displayId)
                        sendMouseEvent(downTime, now, MotionEvent.ACTION_DOWN, x, y, mapped, 0, 0f, 0f, displayId)
                        val ab = mapButtons(added)
                        if (ab != 0) {
                            sendMouseEvent(downTime, now, MotionEvent.ACTION_BUTTON_PRESS, x, y, mapped, ab, 0f, 0f, displayId)
                        }
                    }
                    prev != 0 && buttons != 0 -> {
                        if (added != 0) {
                            sendMouseEvent(downTime, now, MotionEvent.ACTION_BUTTON_PRESS, x, y, mapped, mapButtons(added), 0f, 0f, displayId)
                        }
                        if (removed != 0) {
                            sendMouseEvent(downTime, now, MotionEvent.ACTION_BUTTON_RELEASE, x, y, mapped, mapButtons(removed), 0f, 0f, displayId)
                        }
                        sendMouseEvent(downTime, now, MotionEvent.ACTION_MOVE, x, y, mapped, 0, 0f, 0f, displayId)
                    }
                    prev != 0 && buttons == 0 -> {
                        val ab = mapButtons(removed)
                        if (ab != 0) {
                            sendMouseEvent(downTime, now, MotionEvent.ACTION_BUTTON_RELEASE, x, y, 0, ab, 0f, 0f, displayId)
                        }
                        sendMouseEvent(downTime, now, MotionEvent.ACTION_UP, x, y, 0, 0, 0f, 0f, displayId)
                        sendMouseEvent(now, now, MotionEvent.ACTION_HOVER_ENTER, x, y, 0, 0, 0f, 0f, displayId)
                        sendMouseEvent(now, now, MotionEvent.ACTION_HOVER_MOVE, x, y, 0, 0, 0f, 0f, displayId)
                    }
                    else -> {
                        sendMouseEvent(now, now, MotionEvent.ACTION_HOVER_MOVE, x, y, 0, 0, 0f, 0f, displayId)
                    }
                }

                if (wheel != 0 || pan != 0) {
                    sendMouseEvent(now, now, MotionEvent.ACTION_SCROLL, x, y, mapped, 0, wheel.toFloat(), pan.toFloat(), displayId)
                }

                prevButtons = buttons
            } catch (_: Throwable) {
            }
        }
    }

    override fun mouseExit(x: Float, y: Float, displayId: Int) {
        synchronized(injectLock) {
            try {
                val now = SystemClock.uptimeMillis()
                if (prevButtons != 0) {
                    sendMouseEvent(downTime, now, MotionEvent.ACTION_CANCEL, x, y, 0, 0, 0f, 0f, displayId)
                    prevButtons = 0
                }
                sendMouseEvent(now, now, MotionEvent.ACTION_HOVER_EXIT, x, y, 0, 0, 0f, 0f, displayId)
            } catch (_: Throwable) {
            }
        }
    }

    override fun getPointerSpeed(): Int {
        return try {
            exec("/system/bin/settings", "get", "system", "pointer_speed").trim().toIntOrNull() ?: 0
        } catch (_: Throwable) {
            0
        }
    }

    override fun diagnose(): String {
        val sb = StringBuilder()
        sb.appendLine("uid=${Os.getuid()} android=${android.os.Build.VERSION.SDK_INT} 64bit=${Process.is64Bit()}")
        val nodes = findMouseNodes()
        sb.appendLine("mouses: " + if (nodes.isEmpty()) "NENHUM encontrado" else nodes.joinToString())
        for (path in nodes) {
            sb.append("  $path: ")
            try {
                val fd = Os.open(path, OsConstants.O_RDONLY, 0)
                val err = Evdev.grab(fd)
                Os.close(fd)
                sb.appendLine(if (err == null) "abre OK, captura exclusiva OK" else "abre OK, captura FALHOU ($err)")
            } catch (t: Throwable) {
                sb.appendLine("não abre (${t.message})")
            }
        }
        sb.appendLine(
            "injeção de eventos (XY direto): " + try {
                resolveInjector()
                "OK"
            } catch (t: Throwable) {
                "FALHA (${t.message})"
            }
        )
        sb.appendLine(
            "camada acessibilidade (painel superior): " + if (KvmCursorAccessibilityService.isReady()) "ATIVA (TYPE_ACCESSIBILITY_OVERLAY)" else "INATIVA"
        )
        sb.appendLine(
            "overlay shell secundário: " + when {
                sysOverlayReady -> "ATIVO (tipo=$sysOverlayType)"
                sysOverlayFailed -> "INDISPONÍVEL (${sysOverlayError ?: "erro"})"
                else -> "AGUARDANDO"
            }
        )
        sb.appendLine("dispositivos de entrada (getevent -p):")
        try {
            val all = listInputNodes()
            if (all.isEmpty()) sb.appendLine("  nenhum listado")
            for (n in all) {
                val tags = buildString {
                    if (0 in n.rel && 1 in n.rel) append(" [mouse REL]")
                    if (BTN_LEFT in n.key) append(" [BTN_LEFT]")
                }
                sb.appendLine("  ${n.path} | ${n.name}$tags")
            }
        } catch (t: Throwable) {
            sb.appendLine("  falhou: ${t.message}")
        }
        return sb.toString()
    }

    override fun destroy() {
        cursorHandler.post {
            removeSystemCursorOnThread()
            cursorThread.quitSafely()
        }
        exitProcess(0)
    }
}
