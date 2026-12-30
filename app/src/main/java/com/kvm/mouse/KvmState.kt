package com.kvm.mouse

object KvmState {
    const val UDP_PORT = 45454
    const val DISCOVERY_PORT = 45455

    @Volatile var isRunning = false
    @Volatile var isMaster = true
    @Volatile var activeEdge = "DIREITA"
    @Volatile var targetIp = ""
    @Volatile var connectedPeerIp = ""
    @Volatile var cursorOnSlave = false
    @Volatile var screenWidth = 1080
    @Volatile var screenHeight = 2340
}
