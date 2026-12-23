package com.galaxyflow.mouse.net

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer

class UdpPointerTransport(private val port: Int = 45454) {
    private var socket: DatagramSocket? = null
    private val sendBuffer = ByteBuffer.allocate(PointerPacket.SIZE_BYTES)
    private val rawOut = ByteArray(PointerPacket.SIZE_BYTES)

    fun start() {
        socket = DatagramSocket(port).apply {
            trafficClass = 0x10 // IPTOS_LOWDELAY
            reuseAddress = true
        }
    }

    fun send(packet: PointerPacket, target: InetAddress, targetPort: Int = port) {
        val s = socket ?: return
        packet.writeTo(sendBuffer)
        sendBuffer.get(rawOut, 0, PointerPacket.SIZE_BYTES)
        s.send(DatagramPacket(rawOut, PointerPacket.SIZE_BYTES, target, targetPort))
    }

    fun stop() {
        socket?.close()
        socket = null
    }
}
