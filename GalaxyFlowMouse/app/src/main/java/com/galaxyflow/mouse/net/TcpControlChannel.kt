package com.galaxyflow.mouse.net

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket

class TcpControlChannel(private val port: Int = 45455) {
    private var socket: Socket? = null
    private var out: DataOutputStream? = null
    private var input: DataInputStream? = null

    fun connect(host: String) {
        val s = Socket(host, port).apply {
            tcpNoDelay = true
        }
        socket = s
        out = DataOutputStream(s.getOutputStream())
        input = DataInputStream(s.getInputStream())
    }

    fun sendCommand(cmd: String) {
        out?.writeUTF(cmd)
        out?.flush()
    }

    fun close() {
        socket?.close()
        socket = null
    }
}
