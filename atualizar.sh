rm -rf app/src/main/java/com/kvm/mouse app/src/main/aidl/com/kvm/mouse app/src/main/res/drawable/ic_cursor.xml
mkdir -p .github/workflows app/src/main/aidl/com/kvm/mouse app/src/main/java/com/kvm/mouse app/src/main/res/values

[ -f .gitignore ] || printf 'build/\n.gradle/\nlocal.properties\n*.iml\n.idea/\n' > .gitignore
cat << 'EOF' > settings.gradle.kts
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "AndroidKVM"
include(":app")
EOF

cat << 'EOF' > build.gradle.kts
plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
}
EOF

cat << 'EOF' > gradle.properties
org.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8
org.gradle.parallel=true
org.gradle.caching=true
android.useAndroidX=true
kotlin.code.style=official
android.nonTransitiveRClass=true
EOF

cat << 'EOF' > app/build.gradle.kts
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.kvm.mouse"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.kvm.mouse"
        minSdk = 30
        targetSdk = 34
        versionCode = 14
        versionName = "3.5"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        aidl = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
EOF

cat << 'EOF' > app/src/main/res/values/styles.xml
<resources>
    <style name="Theme.KVM" parent="@android:style/Theme.DeviceDefault.NoActionBar">
        <item name="android:windowBackground">@android:color/black</item>
        <item name="android:statusBarColor">@android:color/black</item>
        <item name="android:navigationBarColor">@android:color/black</item>
    </style>
</resources>
EOF

cat << 'EOF' > app/src/main/AndroidManifest.xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">

    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
    <uses-permission android:name="android.permission.ACCESS_WIFI_STATE" />
    <uses-permission android:name="android.permission.CHANGE_WIFI_MULTICAST_STATE" />
    <uses-permission android:name="android.permission.WAKE_LOCK" />
    <uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />

    <application
        android:allowBackup="true"
        android:label="Android KVM"
        android:theme="@style/Theme.KVM">

        <activity
            android:name=".MainActivity"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>

        <service
            android:name=".KvmService"
            android:exported="false"
            android:foregroundServiceType="specialUse">
            <property
                android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
                android:value="KVM Mouse Sharing over Local Network" />
        </service>

        <provider
            android:name="rikka.shizuku.ShizukuProvider"
            android:authorities="${applicationId}.shizuku"
            android:multiprocess="false"
            android:enabled="true"
            android:exported="true"
            android:permission="android.permission.INTERACT_ACROSS_USERS_FULL" />
    </application>
</manifest>
EOF

cat << 'EOF' > app/src/main/aidl/com/kvm/mouse/IPrivileged.aidl
package com.kvm.mouse;

interface IPrivileged {
    int startRemote(String host, int port) = 1;
    oneway void stopRemote() = 2;
    oneway void wakeScreen() = 3;
    oneway void sleepScreen() = 4;

    boolean mouseCreate() = 5;
    oneway void mouseReport(int buttons, int dx, int dy, int wheel, int pan) = 6;
    oneway void mousePlace(int slamX, int slamY, int moveX, int moveY) = 7;
    void mouseDestroy() = 8;

    String diagnose() = 9;

    void destroy() = 16777114;
}
EOF

cat << 'EOF' > app/src/main/java/com/kvm/mouse/KvmState.kt
package com.kvm.mouse

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Edge(val label: String) {
    LEFT("Esquerda"),
    RIGHT("Direita"),
    TOP("Em cima"),
    BOTTOM("Embaixo");

    val opposite: Edge
        get() = when (this) {
            LEFT -> RIGHT
            RIGHT -> LEFT
            TOP -> BOTTOM
            BOTTOM -> TOP
        }
}

data class PeerDevice(val name: String, val host: InetAddress)

object KvmState {
    const val PORT = 45678

    val isMaster = MutableStateFlow(true)
    val running = MutableStateFlow(false)
    val shizuku = MutableStateFlow(false)
    val status = MutableStateFlow("")
    val logLines = MutableStateFlow<List<String>>(emptyList())
    val peers = MutableStateFlow>(emptyMap())
    val edges = MutableStateFlow>(emptyMap())

    @Volatile var armed = true

    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun log(msg: String) {
        val line = "${clock.format(Date())} $msg"
        logLines.update { (it + line).takeLast(40) }
    }

    fun setStatus(msg: String) {
        if (status.value != msg) {
            status.value = msg
            log(msg)
        }
    }
}
EOF

cat << 'EOF' > app/src/main/java/com/kvm/mouse/Net.kt
package com.kvm.mouse

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.Executors

object Proto {
    const val REPORT: Byte = 1
    const val ENTER: Byte = 2
    const val ACK: Byte = 3
    const val LEAVE: Byte = 4
    const val RETURN: Byte = 5
    const val PING: Byte = 6
    const val HELLO: Byte = 7
}

object Net {
    private val tx = Executors.newSingleThreadExecutor { r -> Thread(r, "kvm-tx").apply { isDaemon = true } }
    private val broadcastAddr: InetAddress by lazy { InetAddress.getByName("255.255.255.255") }

    @Volatile private var socket: DatagramSocket? = null

    fun open(): DatagramSocket {
        val s = DatagramSocket(null as SocketAddress?)
        s.reuseAddress = true
        s.broadcast = true
        runCatching { s.trafficClass = 0x10 }
        s.bind(InetSocketAddress(KvmState.PORT))
        socket = s
        return s
    }

    fun close() {
        socket?.close()
        socket = null
    }

    private fun post(host: InetAddress, data: ByteArray, copies: Int = 1) {
        tx.execute {
            val s = socket ?: return@execute
            val p = DatagramPacket(data, data.size, host, KvmState.PORT)
            try {
                repeat(copies) { s.send(p) }
            } catch (_: Exception) {
            }
        }
    }

    private fun frame(type: Byte, size: Int, fill: ByteBuffer.() -> Unit): ByteArray {
        val b = ByteBuffer.allocate(1 + size)
        b.put(type)
        b.fill()
        return b.array()
    }

    fun enter(host: InetAddress, edge: Edge, ratio: Float, session: Int) =
        post(host, frame(Proto.ENTER, 9) { put(edge.ordinal.toByte()); putFloat(ratio); putInt(session) }, 3)

    fun ack(host: InetAddress, session: Int) = post(host, frame(Proto.ACK, 4) { putInt(session) }, 2)
    fun leave(host: InetAddress) = post(host, frame(Proto.LEAVE, 0) {}, 2)
    fun ret(host: InetAddress) = post(host, frame(Proto.RETURN, 0) {}, 3)
    fun ping(host: InetAddress) = post(host, frame(Proto.PING, 0) {})

    fun hello(model: String) {
        val name = model.toByteArray(Charsets.UTF_8)
        post(broadcastAddr, frame(Proto.HELLO, name.size) { put(name) })
    }

    fun localIp(): String = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }
            .sortedByDescending { it.name.startsWith("wlan") }
            .flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull()?.hostAddress
    }.getOrNull() ?: "Desconhecido"
}
EOF

cat << 'EOF' > app/src/main/java/com/kvm/mouse/PrivilegedService.kt
package com.kvm.mouse

import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import java.io.File
import java.io.FileDescriptor
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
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

private const val UHID_DESTROY = 1
private const val UHID_OPEN = 4
private const val UHID_CLOSE = 5
private const val UHID_CREATE2 = 11
private const val UHID_INPUT2 = 12
private const val UHID_CREATE_SIZE = 4376
private const val UHID_NAME = "Samsung Bluetooth Mouse KVM"

private val HID_DESC: ByteArray = intArrayOf(
    0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x09, 0x01, 0xA1, 0x00,
    0x05, 0x09, 0x19, 0x01, 0x29, 0x05, 0x15, 0x00, 0x25, 0x01, 0x95, 0x05, 0x75, 0x01, 0x81, 0x02,
    0x95, 0x01, 0x75, 0x03, 0x81, 0x03,
    0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x16, 0x01, 0x80, 0x26, 0xFF, 0x7F, 0x75, 0x10, 0x95, 0x02, 0x81, 0x06,
    0x09, 0x38, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x01, 0x81, 0x06,
    0x05, 0x0C, 0x0A, 0x38, 0x02, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x01, 0x81, 0x06,
    0xC0, 0xC0
).map { it.toByte() }.toByteArray()

private val NAME_RE = Regex("N: Name=\"(.*)\"")
private val HANDLERS_RE = Regex("H: Handlers=(.*)")
private val EVENT_RE = Regex("event(\\d+)")
private val REL_RE = Regex("B: REL=([0-9a-fA-F ]+)")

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
private val KEY_RE = Regex("B: KEY=([0-9a-fA-F ]+)")

private fun bitSet(mask: String?, bit: Int, wordBits: Int): Boolean {
    val words = mask?.trim()?.split(Regex("\\s+")) ?: return false
    val idx = words.size - 1 - bit / wordBits
    if (idx < 0) return false
    val w = words[idx].toULongOrNull(16) ?: return false
    return ((w shr (bit % wordBits)) and 1UL) == 1UL
}

private fun ByteBuffer.putFixed(s: String, len: Int) {
    val start = position()
    val bytes = s.toByteArray(Charsets.UTF_8)
    put(bytes, 0, minOf(bytes.size, len - 1))
    position(start + len)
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

class PrivilegedService : IPrivileged.Stub() {

    private val inject: (InputEvent) -> Unit by lazy { resolveInjector() }

    private fun key(code: Int) {
        try {
            val now = SystemClock.uptimeMillis()
            for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                inject(KeyEvent(now, now, action, code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
            }
        } catch (_: Throwable) {
        }
    }

    override fun wakeScreen() {
        key(KeyEvent.KEYCODE_WAKEUP)
    }

    override fun sleepScreen() {
        key(KeyEvent.KEYCODE_SLEEP)
    }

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
            .filter { it.name != UHID_NAME && 0 in it.rel && 1 in it.rel }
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
            if (name == UHID_NAME) continue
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
                if (Os.poll(pfd, 100) <= 0) continue
                val n = Os.read(fd, buf, 0, buf.size)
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

    private class UhidDev(val fd: FileDescriptor) {
        @Volatile var alive = true
        @Volatile var ready = false
    }

    private val uhidLock = Any()
    @Volatile private var uhid: UhidDev? = null

    override fun mouseCreate(): Boolean = synchronized(uhidLock) {
        if (uhid != null) return@synchronized true
        var fd: FileDescriptor? = null
        try {
            fd = Os.open("/dev/uhid", OsConstants.O_RDWR, 0)
            Os.write(fd, createEvent(), 0, UHID_CREATE_SIZE)
            val dev = UhidDev(fd)
            uhid = dev
            thread(name = "kvm-uhid", isDaemon = true) { drain(dev) }
            true
        } catch (_: Throwable) {
            fd?.let { runCatching { Os.close(it) } }
            uhid = null
            false
        }
    }

    private fun createEvent(): ByteArray {
        val b = ByteBuffer.allocate(UHID_CREATE_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(UHID_CREATE2)
        b.putFixed(UHID_NAME, 128)
        b.putFixed("kvm/uhid", 64)
        b.putFixed("kvm-uhid-0", 64)
        b.putShort(HID_DESC.size.toShort())
        b.putShort(0x05)
        b.putInt(0x04E8)
        b.putInt(0x7021)
        b.putInt(0x0100)
        b.putInt(0)
        b.put(HID_DESC)
        return b.array()
    }

    private fun drain(dev: UhidDev) {
        val buf = ByteArray(4400)
        val pfd = arrayOf(StructPollfd().also {
            it.fd = dev.fd
            it.events = OsConstants.POLLIN.toShort()
        })
        try {
            while (dev.alive) {
                if (Os.poll(pfd, 100) <= 0) continue
                val n = Os.read(dev.fd, buf, 0, buf.size)
                if (n < 4) break
                when ((buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8)) {
                    UHID_OPEN -> dev.ready = true
                    UHID_CLOSE -> dev.ready = false
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { Os.close(dev.fd) }
        }
    }

    private fun waitReady(dev: UhidDev) {
        var waited = 0
        while (!dev.ready && dev.alive && waited < 600) {
            Thread.sleep(5)
            waited += 5
        }
        dev.ready = true
    }

    private fun writeReport(dev: UhidDev, buttons: Int, dx: Int, dy: Int, wheel: Int, pan: Int) {
        val b = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(UHID_INPUT2)
        b.putShort(7)
        b.put(buttons.toByte())
        b.putShort(dx.toShort())
        b.putShort(dy.toShort())
        b.put(wheel.toByte())
        b.put(pan.toByte())
        try {
            Os.write(dev.fd, b.array(), 0, 13)
        } catch (_: Throwable) {
        }
    }

    override fun mouseReport(buttons: Int, dx: Int, dy: Int, wheel: Int, pan: Int) {
        val dev = uhid ?: return
        waitReady(dev)
        var rx = dx
        var ry = dy
        var w = wheel
        var p = pan
        do {
            val sx = rx.coerceIn(-32767, 32767)
            val sy = ry.coerceIn(-32767, 32767)
            writeReport(dev, buttons, sx, sy, w, p)
            rx -= sx
            ry -= sy
            w = 0
            p = 0
        } while (rx != 0 || ry != 0)
    }

    override fun mousePlace(slamX: Int, slamY: Int, moveX: Int, moveY: Int) {
        val dev = uhid ?: return
        waitReady(dev)
        repeat(3) {
            writeReport(dev, 0, slamX * 20000, slamY * 20000, 0, 0)
            Thread.sleep(2)
        }
        var rx = moveX
        var ry = moveY
        while ((rx != 0 || ry != 0) && dev.alive) {
            val sx = rx.coerceIn(-24, 24)
            val sy = ry.coerceIn(-24, 24)
            writeReport(dev, 0, sx, sy, 0, 0)
            rx -= sx
            ry -= sy
            Thread.sleep(1)
        }
    }

    override fun mouseDestroy() {
        val dev = synchronized(uhidLock) {
            val d = uhid
            uhid = null
            d
        } ?: return
        try {
            val b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(UHID_DESTROY)
            Os.write(dev.fd, b.array(), 0, 4)
        } catch (_: Throwable) {
        }
        dev.alive = false
    }

    override fun diagnose(): String {
        val sb = StringBuilder()
        sb.appendLine("uid=${Os.getuid()} android=${android.os.Build.VERSION.SDK_INT} 64bit=${Process.is64Bit()}")
        sb.appendLine(
            "/dev/uhid: " + try {
                Os.close(Os.open("/dev/uhid", OsConstants.O_RDWR, 0))
                "abre OK"
            } catch (t: Throwable) {
                "FALHA (${t.message})"
            }
        )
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
            "injeção de teclas: " + try {
                resolveInjector()
                "OK"
            } catch (t: Throwable) {
                "FALHA (${t.message})"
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
        exitProcess(0)
    }
}
EOF

cat << 'EOF' > app/src/main/java/com/kvm/mouse/KvmService.kt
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
import android.os.Looper
import android.os.IBinder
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
import kotlin.math.abs
import kotlin.concurrent.thread

class KvmService : Service() {

    companion object {
        const val ACTION_ABORT = "com.kvm.mouse.ABORT"
        private const val CHANNEL = "kvm"
        private const val EXIT_PUSH = 30f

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

    @Volatile private var priv: IPrivileged? = null
    private var socket: DatagramSocket? = null
    private var cpuLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var mcastLock: WifiManager.MulticastLock? = null

    private val strips = mutableListOf<View>()
    private var screenW = 1080
    private var screenH = 2400
    @Volatile private var remotePeer: PeerDevice? = null
    @Volatile private var remoteActive = false
    @Volatile private var grabbed = false
    @Volatile private var pendingSession = 0
    @Volatile private var lastPing = 0L

    @Volatile private var active = false
    @Volatile private var placing = false
    private var entry: Edge? = null
    private var masterAddr: InetAddress? = null
    private var lastSession = 0
    private var px = 0f
    private var py = 0f
    private var push = 0f
    private var reportsInSession = 0

    private val mainHandler = Handler(Looper.getMainLooper())
    private var probe: View? = null
    @Volatile private var probeX = 0f
    @Volatile private var probeY = 0f
    @Volatile private var probeSeq = 0
    @Volatile private var spanW = 1080f
    @Volatile private var spanH = 2400f

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(packageName, PrivilegedService::class.java.name))
            .daemon(false).processNameSuffix("kvm").debuggable(false).version(31)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            priv = IPrivileged.Stub.asInterface(service)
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
        override fun onDisplayAdded(displayId: Int) {
            onDisplaysChanged()
        }

        override fun onDisplayRemoved(displayId: Int) {
            onDisplaysChanged()
        }

        override fun onDisplayChanged(displayId: Int) {
            onDisplaysChanged()
        }
    }

    private val screenOn = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (remoteActive && !grabbed) runCatching { priv?.sleepScreen() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        wm = getSystemService(WindowManager::class.java)
        KvmState.armed = true
        KvmState.log("serviço iniciado como ${if (isMaster) "MESTRE" else "ESCRAVO"} · IP ${Net.localIp()}")
        measure()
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
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, null)

        if (isMaster) {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenOn, IntentFilter(Intent.ACTION_SCREEN_ON), Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenOn, IntentFilter(Intent.ACTION_SCREEN_ON))
            }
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
                    Net.hello(Build.MODEL)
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
        ui.cancel()
        bg.cancel()
        Net.close()
        strips.forEach { runCatching { wm.removeView(it) } }
        probe?.let { runCatching { wm.removeView(it) } }
        runCatching { unregisterReceiver(screenOn) }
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
            Proto.REPORT -> if (!isMaster && active && !placing) onReport(b)
            Proto.ENTER -> if (!isMaster) onEnter(from, Edge.entries[b.get().toInt()], b.getFloat(), b.getInt())
            Proto.LEAVE -> if (!isMaster) deactivate()
            Proto.ACK -> if (isMaster) onAck(b.getInt())
            Proto.RETURN -> if (isMaster) finishRemote()
            Proto.PING -> if (isMaster) lastPing = SystemClock.elapsedRealtime()
            Proto.HELLO -> if (isMaster) {
                val name = String(b.array(), b.position(), b.remaining(), Charsets.UTF_8)
                val key = from.hostAddress ?: return
                val peer = PeerDevice("$name ($key)", from)
                KvmState.peers.update { if (it[key] == peer) it else it + (key to peer) }
            }
        }
    }

    private fun rebuildStrips() {
        strips.forEach { runCatching { wm.removeView(it) } }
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
        val ratio = (if (horizontal) ev.rawY / screenH else ev.rawX / screenW).coerceIn(0f, 1f)
        KvmState.log("mouse tocou a borda ${edge.label}")
        startCrossing(edge, peer, ratio)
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
        Net.enter(peer.host, edge, ratio, pendingSession)
        KvmState.log("ENTER enviado a ${peer.host.hostAddress} (sessão $pendingSession)")
        val session = pendingSession
        ui.launch {
            delay(1500)
            if (pendingSession == session && remotePeer === peer && !remoteActive) {
                abortRemote("Escravo não respondeu (sem ACK)")
            }
        }
    }

    private fun onAck(session: Int) {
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

    private fun finishRemote() {
        if (remotePeer == null) return
        remotePeer = null
        remoteActive = false
        grabbed = false
        runCatching {
            priv?.stopRemote()
            priv?.wakeScreen()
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

    private fun onEnter(from: InetAddress, masterEdge: Edge, ratio: Float, session: Int) {
        if (session == lastSession) {
            Net.ack(from, session)
            return
        }
        val p = priv
        if (p == null) {
            KvmState.setStatus("Escravo: Shizuku não conectado")
            Net.ret(from)
            return
        }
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
        lastSession = session
        masterAddr = from
        val e = masterEdge.opposite
        entry = e
        val w = spanW
        val h = spanH
        val (sx, sy, mx, my) = when (e) {
            Edge.LEFT -> listOf(-1, -1, 0, (ratio * h).toInt())
            Edge.RIGHT -> listOf(1, -1, 0, (ratio * h).toInt())
            Edge.TOP -> listOf(-1, -1, (ratio * w).toInt(), 0)
            Edge.BOTTOM -> listOf(-1, 1, (ratio * w).toInt(), 0)
        }
        when (e) {
            Edge.LEFT -> { px = 0f; py = ratio * h }
            Edge.RIGHT -> { px = w; py = ratio * h }
            Edge.TOP -> { px = ratio * w; py = 0f }
            Edge.BOTTOM -> { px = ratio * w; py = h }
        }
        push = 0f
        reportsInSession = 0
        placing = true
        active = true
        Net.ack(from, session)
        KvmState.setStatus("Seta do Mestre ativa")

        thread(name = "kvm-place", isDaemon = true) {
            try {
                placeCursor(p, e, ratio, sx, sy, mx, my)
            } catch (t: Throwable) {
                KvmState.log("erro ao posicionar a seta: ${t.message}")
            } finally {
                placing = false
            }
        }
    }

    private fun onMain(block: () -> Unit) {
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        latch.await(250, TimeUnit.MILLISECONDS)
    }

    private fun showProbe(): Boolean {
        if (!Settings.canDrawOverlays(this)) return false
        var ok = false
        onMain {
            val v = View(this)
            v.setOnHoverListener { _, ev ->
                probeX = ev.rawX
                probeY = ev.rawY
                probeSeq++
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
            try {
                wm.addView(v, lp)
                probe = v
                ok = true
            } catch (t: Throwable) {
                KvmState.log("sonda de posição falhou: ${t.message}")
            }
        }
        return ok
    }

    private fun hideProbe() {
        onMain {
            probe?.let { runCatching { wm.removeView(it) } }
            probe = null
        }
    }

    private fun waitHover(since: Int, timeoutMs: Long): Boolean {
        val t0 = SystemClock.elapsedRealtime()
        while (probeSeq == since && SystemClock.elapsedRealtime() - t0 < timeoutMs) Thread.sleep(4)
        return probeSeq != since
    }

    private fun placeCursor(p: IPrivileged, e: Edge, ratio: Float, sx: Int, sy: Int, mx: Int, my: Int) {
        if (!showProbe()) {
            p.mousePlace(sx, sy, mx, my)
            return
        }
        try {
            val horizontal = e == Edge.LEFT || e == Edge.RIGHT
            val seq0 = probeSeq
            if (horizontal) {
                p.mouseReport(0, 0, 2, 0, 0)
                p.mouseReport(0, 0, -2, 0, 0)
            } else {
                p.mouseReport(0, 2, 0, 0, 0)
                p.mouseReport(0, -2, 0, 0, 0)
            }
            if (!waitHover(seq0, 300)) {
                p.mousePlace(sx, sy, mx, my)
                return
            }

            val slamX = if (e == Edge.LEFT) -1 else if (e == Edge.RIGHT) 1 else 0
            val slamY = if (e == Edge.TOP) -1 else if (e == Edge.BOTTOM) 1 else 0
            if (slamX != 0 || slamY != 0) {
                p.mousePlace(slamX, slamY, 0, 0)
                Thread.sleep(15)
            }

            val target = if (horizontal) ratio * screenH else ratio * screenW
            val t0 = SystemClock.elapsedRealtime()

            while (active && SystemClock.elapsedRealtime() - t0 < 220) {
                val cur = if (horizontal) probeY else probeX
                val err = target - cur
                if (abs(err) <= 12f) break
                val step = err.coerceIn(-24f, 24f).toInt()
                if (step == 0) break
                val seq = probeSeq
                if (horizontal) p.mouseReport(0, 0, step, 0, 0) else p.mouseReport(0, step, 0, 0, 0)
                waitHover(seq, 25)
            }

            val now = if (horizontal) probeY else probeX
            if (horizontal) py = now.coerceIn(0f, spanH) else px = now.coerceIn(0f, spanW)
        } finally {
            hideProbe()
        }
    }

    private fun onReport(b: ByteBuffer) {
        val buttons = b.get().toInt() and 0xFF
        val dx = b.getShort().toInt()
        val dy = b.getShort().toInt()
        val wheel = b.get().toInt()
        val pan = b.get().toInt()
        val e = entry ?: return
        if (reportsInSession++ == 0) KvmState.log("primeiro movimento recebido (dx=$dx, dy=$dy)")

        val nx = px + dx
        val ny = py + dy
        val beyond = when (e) {
            Edge.LEFT -> -nx
            Edge.RIGHT -> nx - spanW
            Edge.TOP -> -ny
            Edge.BOTTOM -> ny - spanH
        }
        push = if (beyond > 0f) push + beyond else 0f
        if (push >= EXIT_PUSH) {
            leaveToMaster()
            return
        }
        px = nx.coerceIn(0f, spanW)
        py = ny.coerceIn(0f, spanH)
        try {
            priv?.mouseReport(buttons, dx, dy, wheel, pan)
        } catch (_: Throwable) {
        }
    }

    private fun leaveToMaster() {
        val m = masterAddr
        deactivate()
        if (m != null) Net.ret(m)
    }

    private fun deactivate() {
        if (!active) return
        active = false
        placing = false
        try {
            priv?.mouseReport(0, 0, 0, 0, 0)
            priv?.mouseDestroy()
        } catch (_: Throwable) {
        }
        KvmState.setStatus("Seta devolvida ao Mestre")
    }
}
EOF

cat << 'EOF' > app/src/main/java/com/kvm/mouse/MainActivity.kt
package com.kvm.mouse

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.net.InetAddress

class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var ipText: TextView
    private lateinit var statusText: TextView
    private lateinit var btnMaster: Button
    private lateinit var btnSlave: Button
    private lateinit var edgesBox: LinearLayout
    private lateinit var slaveHint: TextView
    private lateinit var btnOverlay: Button
    private lateinit var btnToggle: Button
    private lateinit var logText: TextView
    private val edgeButtons = mutableMapOf<Edge, Button>()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(value: String, size: Float, color: Int = Color.WHITE) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun LinearLayout.put(v: View, top: Int = 12) {
        addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(40), dp(20), dp(24))
        }

        root.put(text("Android KVM 3.5", 24f), 0)
        ipText = text("", 14f, Color.rgb(102, 187, 106))
        root.put(ipText, 4)
        statusText = text("", 13f, Color.LTGRAY)
        root.put(statusText, 8)

        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnMaster = button("Mestre (mouse aqui)") { KvmState.isMaster.value = true }
        btnSlave = button("Escravo (recebe a seta)") { KvmState.isMaster.value = false }
        modeRow.addView(btnMaster, LinearLayout.LayoutParams(0, -2, 1f))
        modeRow.addView(btnSlave, LinearLayout.LayoutParams(0, -2, 1f))
        root.put(modeRow, 16)

        edgesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        edgesBox.put(text("Celulares escravos nas bordas (segure um botão para testar sem mouse):", 14f), 0)
        Edge.entries.forEach { edge ->
            val b = button("") { pickPeer(edge) }
            b.setOnLongClickListener {
                testEdge(edge)
                true
            }
            edgeButtons[edge] = b
            edgesBox.put(b, 4)
        }
        root.put(edgesBox, 16)

        slaveHint = text(
            "Botão esquerdo, direito (menu/voltar), meio e roda funcionam nativamente: " +
                "o escravo enxerga um mouse Bluetooth real. No DeX ative \"Fluxo do ponteiro para a tela do telefone\". " +
                "Permita \"sobrepor apps\" também no escravo para a seta entrar na mesma altura da saída.",
            12f, Color.GRAY
        )
        root.put(slaveHint, 16)

        root.put(button("1. Autorizar Shizuku (Mestre e Escravo)") { requestShizuku() }, 16)
        btnOverlay = button("2. Permitir sobrepor apps (Mestre e Escravo)") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        root.put(btnOverlay, 8)

        btnToggle = button("") {
            if (!KvmState.running.value && !Settings.canDrawOverlays(this) && KvmState.isMaster.value) {
                toast("Ative \"Sobrepor apps\" primeiro")
                return@button
            }
            val i = Intent(this, KvmService::class.java)
            if (KvmState.running.value) stopService(i) else startForegroundService(i)
        }
        btnToggle.setTextColor(Color.WHITE)
        root.put(btnToggle, 20)

        root.put(button("Diagnóstico (Shizuku, mouse, uhid)") { runDiagnosis() }, 12)
        logText = text("", 11f, Color.GRAY).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        root.put(logText, 16)
        root.put(button("Copiar log") { copyText(KvmState.logLines.value.joinToString("\n")) }, 8)

        setContentView(ScrollView(this).apply { addView(root) })

        scope.launch {
            combine(
                KvmState.isMaster, KvmState.running, KvmState.edges, KvmState.status, KvmState.shizuku
            ) { _, _, _, _, _ -> }.collect { render() }
        }
        scope.launch { KvmState.logLines.collect { renderLog() } }
    }

    override fun onResume() {
        super.onResume()
        ipText.text = "IP deste aparelho: ${Net.localIp()}"
        render()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun render() {
        val master = KvmState.isMaster.value
        val running = KvmState.running.value
        btnMaster.isEnabled = !running
        btnSlave.isEnabled = !running
        btnMaster.alpha = if (master) 1f else 0.45f
        btnSlave.alpha = if (master) 0.45f else 1f
        edgesBox.visibility = if (master) View.VISIBLE else View.GONE
        slaveHint.visibility = if (master) View.GONE else View.VISIBLE
        Edge.entries.forEach {
            edgeButtons[it]?.text = "${it.label}: ${KvmState.edges.value[it]?.name ?: "Nenhum"}"
        }
        btnToggle.text = if (running) "PARAR SERVIÇO" else "INICIAR SERVIÇO"
        btnToggle.setBackgroundColor(if (running) 0xFFB71C1C.toInt() else 0xFF1B5E20.toInt())
        btnOverlay.visibility = if (Settings.canDrawOverlays(this)) View.GONE else View.VISIBLE
        val shizuku = if (KvmState.shizuku.value) "Shizuku: conectado" else "Shizuku: desconectado"
        statusText.text = listOf(shizuku, KvmState.status.value).filter { it.isNotEmpty() }.joinToString("\n")
    }

    private fun renderLog() {
        logText.text = KvmState.logLines.value.joinToString("\n").ifEmpty { "(log vazio)" }
    }

    private fun copyText(value: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("kvm", value))
        toast("Copiado")
    }

    private fun runDiagnosis() {
        toast("Consultando o Shizuku…")
        Thread {
            val report = KvmService.diagnose()
            KvmState.log("diagnóstico:\n$report")
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle("Diagnóstico")
                    .setMessage(report)
                    .setPositiveButton("OK", null)
                    .setNeutralButton("Copiar") { _, _ -> copyText(report) }
                    .show()
            }
        }.start()
    }

    private fun testEdge(edge: Edge) {
        if (!KvmState.running.value || !KvmState.isMaster.value) {
            toast("Inicie o serviço no modo Mestre")
            return
        }
        if (KvmService.testEnter(edge)) toast("Teste iniciado: mexa o mouse") else toast("Nenhum celular escolhido nesta borda")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun pickPeer(edge: Edge) {
        val peers = KvmState.peers.value.values.toList()
        val items = (listOf("Nenhum", "Digitar IP manualmente…") + peers.map { it.name }).toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Celular na borda: ${edge.label}")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> KvmState.edges.update { it - edge }
                    1 -> typeIp(edge)
                    else -> KvmState.edges.update { it + (edge to peers[which - 2]) }
                }
            }
            .show()
    }

    private fun typeIp(edge: Edge) {
        val input = EditText(this).apply {
            hint = "Ex: 192.168.1.45"
            inputType = InputType.TYPE_CLASS_PHONE
        }
        AlertDialog.Builder(this)
            .setTitle("IP do escravo (${edge.label})")
            .setView(input)
            .setPositiveButton("Salvar") { _, _ ->
                val ip = input.text.toString().trim()
                if (Regex("\\d{1,3}(\\.\\d{1,3}){3}").matches(ip)) {
                    val peer = PeerDevice("Manual ($ip)", InetAddress.getByName(ip))
                    KvmState.edges.update { it + (edge to peer) }
                } else {
                    toast("IP inválido")
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun requestShizuku() {
        try {
            when {
                !Shizuku.pingBinder() -> toast("Abra o app Shizuku e inicie o serviço primeiro.")
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> toast("Shizuku já autorizado!")
                else -> Shizuku.requestPermission(1001)
            }
        } catch (e: Throwable) {
            toast("Erro Shizuku: ${e.message}")
        }
    }
}
EOF

cat << 'EOF' > .github/workflows/build.yml
name: Build Android APK

on:
  push:
    branches: [ main ]
  workflow_dispatch:

jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - name: Set up JDK 17
        uses: actions/setup-java@v4
        with:
          java-version: '17'
          distribution: 'temurin'
      - name: Setup Gradle
        uses: gradle/actions/setup-gradle@v3
        with:
          gradle-version: '8.7'
      - name: Build Debug APK
        run: gradle assembleDebug
      - name: Upload APK
        uses: actions/upload-artifact@v4
        with:
          name: Android-KVM-APK
          path: app/build/outputs/apk/debug/app-debug.apk
EOF

git add -A
git commit -m "v3.5: posicionamento assincrono sem engasgo e passos curtos sem aceleracao" || true
git push
