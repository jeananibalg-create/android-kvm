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

    fun enter(host: InetAddress, edge: Edge, ratio: Float, session: Int, pointerSpeed: Int = 0, mW: Int = 0, mH: Int = 0) =
        post(host, frame(Proto.ENTER, 18) {
            put(edge.ordinal.toByte())
            putFloat(ratio)
            putInt(session)
            put(pointerSpeed.coerceIn(-7, 7).toByte())
            putInt(mW)
            putInt(mH)
        }, 3)

    fun ack(host: InetAddress, session: Int, w: Int = 0, h: Int = 0) =
        post(host, frame(Proto.ACK, 12) { putInt(session); putInt(w); putInt(h) }, 2)

    fun leave(host: InetAddress) = post(host, frame(Proto.LEAVE, 0) {}, 2)
    fun ret(host: InetAddress, ratio: Float = -1f) = post(host, frame(Proto.RETURN, 4) { putFloat(ratio) }, 3)
    fun ping(host: InetAddress) = post(host, frame(Proto.PING, 0) {})

    fun hello(model: String, w: Int = 0, h: Int = 0) {
        val name = model.toByteArray(Charsets.UTF_8)
        post(broadcastAddr, frame(Proto.HELLO, 8 + name.size) { putInt(w); putInt(h); put(name) })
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
