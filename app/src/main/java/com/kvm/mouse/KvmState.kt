package com.kvm.mouse
import kotlinx.coroutines.flow.*
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.*
enum class Edge(val label: String) {
  LEFT("Esquerda"), RIGHT("Direita"), TOP("Em cima"), BOTTOM("Embaixo");
  val opposite get() = when(this){ LEFT -> RIGHT; RIGHT -> LEFT; TOP -> BOTTOM; BOTTOM -> TOP }
}
data class PeerDevice(val name: String, val host: InetAddress, val width: Int = 0, val height: Int = 0)
object KvmState {
  const val PORT = 45678
  val isMaster = MutableStateFlow(true)
  val running = MutableStateFlow(false)
  val shizuku = MutableStateFlow(false)
  val status = MutableStateFlow("")
  val logLines = MutableStateFlow(emptyList<String>())
  val peers = MutableStateFlow(emptyMap<String, PeerDevice>())
  val edges = MutableStateFlow(emptyMap<Edge, PeerDevice>())
  @Volatile var armed = true
  private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
  @Synchronized fun log(msg: String) { val l = "${clock.format(Date())} $msg"; logLines.update { (it + l).takeLast(40) } }
  fun setStatus(msg: String) { if (status.value != msg) { status.value = msg; log(msg) } }
}
