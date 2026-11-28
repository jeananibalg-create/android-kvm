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

data class PeerDevice(val name: String, val host: InetAddress, val width: Int = 0, val height: Int = 0)

object KvmState {
    const val PORT = 45678

    val isMaster = MutableStateFlow(true)
    val running = MutableStateFlow(false)
    val shizuku = MutableStateFlow(false)
    val status = MutableStateFlow("")
    val logLines = MutableStateFlow<List<String>>(emptyList())
    val peers = MutableStateFlow<Map<String, PeerDevice>>(emptyMap())
    val edges = MutableStateFlow<Map<Edge, PeerDevice>>(emptyMap())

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
