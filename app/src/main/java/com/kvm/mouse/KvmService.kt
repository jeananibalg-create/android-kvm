package com.kvm.mouse

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import java.net.DatagramPacket
import java.net.DatagramSocket
import kotlin.concurrent.thread

class KvmService : Service() {

    private var serverSocket: DatagramSocket? = null
    private var discoverySocket: DatagramSocket? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        KvmState.isRunning = true
        startDiscoveryListener()
        if (!KvmState.isMaster) {
            startUdpReceiver()
        } else {
            thread {
                while (KvmState.isRunning) {
                    if (KvmState.targetIp.isBlank()) {
                        Net.broadcastDiscovery("MASTER")
                    }
                    Thread.sleep(2000)
                }
            }
        }
    }

    private fun startForegroundNotification() {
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
            .setContentText(if (KvmState.isMaster) "Modo Mestre ativo" else "Modo Escravo aguardando...")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()
        startForeground(516, notif)
    }

    private fun startDiscoveryListener() {
        thread {
            try {
                discoverySocket = DatagramSocket(KvmState.DISCOVERY_PORT)
                val buf = ByteArray(256)
                while (KvmState.isRunning) {
                    val packet = DatagramPacket(buf, buf.size)
                    discoverySocket?.receive(packet)
                    val msg = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val senderIp = packet.address.hostAddress ?: continue
                    if (msg.startsWith("KVM_DISCOVER:MASTER") && !KvmState.isMaster) {
                        val reply = "KVM_DISCOVER:SLAVE".toByteArray(Charsets.UTF_8)
                        discoverySocket?.send(DatagramPacket(reply, reply.size, packet.address, KvmState.DISCOVERY_PORT))
                    } else if (msg.startsWith("KVM_DISCOVER:SLAVE") && KvmState.isMaster) {
                        KvmState.targetIp = senderIp
                    }
                }
            } catch (_: Exception) { }
        }
    }

    private fun startUdpReceiver() {
        thread {
            try {
                serverSocket = DatagramSocket(KvmState.UDP_PORT)
                val buf = ByteArray(512)
                while (KvmState.isRunning) {
                    val packet = DatagramPacket(buf, buf.size)
                    serverSocket?.receive(packet)
                    val payload = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    handleEvent(payload)
                }
            } catch (_: Exception) { }
        }
    }

    private fun handleEvent(payload: String) {
        // Formato direto XY: M:x,y | C:x,y | R:0
        val parts = payload.split(":")
        if (parts.size < 2) return
        when (parts[0]) {
            "R" -> {
                KvmState.cursorOnSlave = false
            }
            "M" -> {
                KvmState.cursorOnSlave = true
            }
        }
    }

    override fun onDestroy() {
        KvmState.isRunning = false
        try { serverSocket?.close() } catch (_: Exception) {}
        try { discoverySocket?.close() } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
