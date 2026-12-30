package com.kvm.mouse

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

object Net {
    private var sendSocket: DatagramSocket? = null

    fun sendPacket(ip: String, payload: String) {
        if (ip.isBlank()) return
        try {
            if (sendSocket == null || sendSocket!!.isClosed) {
                sendSocket = DatagramSocket()
            }
            val bytes = payload.toByteArray(Charsets.UTF_8)
            val addr = InetAddress.getByName(ip)
            val packet = DatagramPacket(bytes, bytes.size, addr, KvmState.UDP_PORT)
            sendSocket?.send(packet)
        } catch (_: Exception) { }
    }

    fun broadcastDiscovery(role: String) {
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                val msg = "KVM_DISCOVER:$role".toByteArray(Charsets.UTF_8)
                val packet = DatagramPacket(
                    msg,
                    msg.size,
                    InetAddress.getByName("255.255.255.255"),
                    KvmState.DISCOVERY_PORT
                )
                socket.send(packet)
            }
        } catch (_: Exception) { }
    }
}
