package com.kvm.mouse

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import kotlin.concurrent.thread

class KvmService : Service() {

    private var serverSocket: DatagramSocket? = null
    private var discoverySocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification("Iniciando rede...")
        KvmState.isRunning = true
        KvmState.connectedPeerIp = ""
        multicastLock = Net.acquireMulticastLock(this)

        startDiscoveryListener()
        if (!KvmState.isMaster) {
            startUdpReceiver()
            thread {
                while (KvmState.isRunning) {
                    Net.broadcastDiscovery(this, "SLAVE")
                    Thread.sleep(2000)
                }
            }
        } else {
            if (KvmState.targetIp.isNotBlank()) {
                KvmState.connectedPeerIp = KvmState.targetIp
            }
            thread {
                while (KvmState.isRunning) {
                    if (KvmState.targetIp.isBlank()) {
                        Net.broadcastDiscovery(this, "MASTER")
                    }
                    Thread.sleep(2000)
                }
            }
        }
    }

    private fun startForegroundNotification(text: String) {
        val channelId = "kvm_v516_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Android KVM 5.16",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notif = Notification.Builder(this, channelId)
            .setContentTitle("Android KVM v5.16")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()
        startForeground(516, notif)
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        val notif = Notification.Builder(this, "kvm_v516_channel")
            .setContentTitle("Android KVM v5.16")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()
        nm.notify(516, notif)
    }

    private fun startDiscoveryListener() {
        thread {
            try {
                discoverySocket = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(KvmState.DISCOVERY_PORT))
                }
                val buf = ByteArray(256)
                val myIp = Net.getLocalIpAddress()

                while (KvmState.isRunning) {
                    val packet = DatagramPacket(buf, buf.size)
                    discoverySocket?.receive(packet)
                    val msg = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val senderIp = packet.address.hostAddress ?: continue
                    if (senderIp == myIp) continue

                    val parts = msg.split(":")
                    if (parts.size < 2 || parts[0] != "KVM_DISCOVER") continue
                    val role = parts[1]

                    if (role == "MASTER" && !KvmState.isMaster) {
                        val reply = "KVM_DISCOVER:SLAVE:$myIp".toByteArray(Charsets.UTF_8)
                        discoverySocket?.send(
                            DatagramPacket(reply, reply.size, packet.address, KvmState.DISCOVERY_PORT)
                        )
                        KvmState.connectedPeerIp = senderIp
                        updateNotification("Conectado ao Mestre: $senderIp")
                    } else if (role == "SLAVE" && KvmState.isMaster) {
                        KvmState.targetIp = senderIp
                        KvmState.connectedPeerIp = senderIp
                        updateNotification("Escravo encontrado: $senderIp")
                    }
                }
            } catch (_: Exception) { }
        }
    }

    private fun startUdpReceiver() {
        thread {
            try {
                serverSocket = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(KvmState.UDP_PORT))
                }
                val buf = ByteArray(512)
                while (KvmState.isRunning) {
                    val packet = DatagramPacket(buf, buf.size)
                    serverSocket?.receive(packet)
                    val senderIp = packet.address.hostAddress ?: ""
                    if (senderIp.isNotBlank()) {
                        KvmState.connectedPeerIp = senderIp
                    }
                    val payload = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    if (payload.startsWith("M:")) KvmState.cursorOnSlave = true
                    else if (payload.startsWith("R:")) KvmState.cursorOnSlave = false
                }
            } catch (_: Exception) { }
        }
    }

    override fun onDestroy() {
        KvmState.isRunning = false
        KvmState.connectedPeerIp = ""
        try { multicastLock?.release() } catch (_: Exception) {}
        try { serverSocket?.close() } catch (_: Exception) {}
        try { discoverySocket?.close() } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
