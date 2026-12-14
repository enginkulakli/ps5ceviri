package expo.modules.ps5translator.core

import org.java_websocket.WebSocket
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.framing.CloseFrame
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.protocols.Protocol
import org.java_websocket.server.WebSocketServer
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal interface TvPairingStore {
  val identity: String
  fun pairedIds(): List<String>
  fun readKey(id: String): ByteArray?
  fun saveKey(id: String, key: ByteArray)
  fun removePeer(id: String)
  fun readVerifiedAddress(id: String): String?
  fun saveVerifiedAddress(id: String, address: String)
}

internal data class DiscoveryPeer(val id: String, val ip: String?, val numeric: Boolean = false)

internal data class DiscoverySnapshot(
  val available: Boolean,
  val error: String?,
  val waiting: List<DiscoveryPeer>,
  val paired: List<DiscoveryPeer>,
)

/**
 * Pure-JVM discovery WebSocket server compatible with Tizen 4.0 `ps5-discovery-v1`.
 *
 * Fixes over 4.0.1:
 *  - Normalizes IPv4-mapped IPv6 (`::ffff:x.x.x.x`) on both remote and local sockets so dual-stack
 *    Android kernels never reject Tizen probes or send non-canonical `host` values.
 *  - Synchronous `start(timeoutMs)` with latch so bind races are detected and retried cleanly.
 *  - Replaces stale pending sessions for the same `tvId` and approves the newest live session.
 *  - Persists each paired TV's latest cryptographically verified IP across reconnects and restarts.
 */
internal class TvDiscoveryCore(
  private val store: TvPairingStore,
  private val subtitlePort: Int,
  private val discoveryPort: Int = 8790,
  private val allowLoopback: Boolean = false,
  private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
  private val localIpProvider: () -> String? = { null },
  private val onPeerVerified: (id: String, address: String) -> Unit = { _, _ -> },
) {
  companion object {
    const val DEFAULT_PORT = 8790
    const val PATH = "/ps5-discovery"
    private const val SESSION_TTL_MS = 90_000L
    private const val MAX_SESSIONS = 32
  }

  private val identity = store.identity
  private val peerGate = Any()

  // Serialize revocation with discover/authenticate, including callbacks. A
  // challenge issued before deletion must never restore either key or IP.
  fun forget(id: String, onRemoved: (String?) -> Unit = {}) = synchronized(peerGate) {
    require(DeviceDiscoveryProof.validId(id) && id in store.pairedIds())
    val address = pairedAddresses[id] ?: store.readVerifiedAddress(id)
    store.removePeer(id)
    pairedAddresses.remove(id)
    sessions.entries.forEach { (conn, exchange) ->
      synchronized(exchange) {
        if (exchange.id == id) {
          exchange.finished = true
          exchange.key?.fill(0)
          exchange.key = null
          exchange.pairing = null
          sessions.remove(conn, exchange)
          runCatching { conn.close(CloseFrame.POLICY_VALIDATION) }
        }
      }
    }
    onRemoved(address)
  }
  private val sessions = ConcurrentHashMap<WebSocket, Exchange>()
  private val pairedAddresses = ConcurrentHashMap<String, String>()
  @Volatile private var server: Inner? = null
  @Volatile private var error: String? = null
  @Volatile private var started = false
  @Volatile private var stopped = false

  private class Exchange(val opened: Long, val address: String, val target: String) {
    var id = ""
    var sequence = ""
    var key: ByteArray? = null
    var enrollment = false
    var pairing: TvPairingSession? = null
    var finished = false
    fun live(now: Long) = !finished && now - opened < (if (pairing != null) 185_000L else SESSION_TTL_MS)
  }

  @Synchronized
  fun start(timeoutMs: Long = 3000): String? {
    shutdown()
    stopped = false
    started = false
    error = null
    val latch = CountDownLatch(1)
    var bindError: String? = null
    val inner = Inner(discoveryPort, latch) { err -> bindError = err }
    server = inner
    try {
      inner.start()
    } catch (t: Throwable) {
      bindError = t.message ?: t.javaClass.simpleName
      latch.countDown()
    }
    val ok = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    val err = when {
      bindError != null -> "Otomatik TV keşfi başlatılamadı ($bindError). Manuel IP ve port ile bağlanabilirsiniz."
      !ok -> "Otomatik TV keşfi zamanında başlamadı. Manuel IP ve port ile bağlanabilirsiniz."
      else -> null
    }
    if (err != null) {
      error = err
      started = false
      server = null
      runCatching { inner.stop(300) }
    }
    return err
  }

  @Synchronized
  fun shutdown() {
    stopped = true
    started = false
    val current = server
    server = null
    sessions.entries.forEach { (conn, exchange) ->
      synchronized(exchange) {
        exchange.key?.fill(0)
        exchange.key = null
        exchange.finished = true
      }
      runCatching { conn.close(CloseFrame.GOING_AWAY) }
    }
    sessions.clear()
    if (current != null) runCatching { current.stop(500) }
  }

  fun isHealthy(): Boolean = started && !stopped && server != null

  fun boundPort(): Int = server?.port ?: discoveryPort

  fun approve(id: String, code: String) {
    val now = clock()
    val candidate = sessions.entries
      .filter { (conn, exchange) ->
        conn.isOpen && synchronized(exchange) {
          exchange.live(now) && exchange.enrollment && exchange.id == id && exchange.key == null && exchange.pairing?.ready != false
        }
      }
      .maxByOrNull { it.value.opened }
      ?: throw IllegalStateException("Bu TV’nin eşleştirme isteği sona erdi. TV’de yeniden arayın.")
    synchronized(candidate.value) {
      if (!candidate.key.isOpen || !candidate.value.live(clock()) || candidate.value.key != null) {
        throw IllegalStateException("Bu TV’nin eşleştirme isteği sona erdi.")
      }
      val pairing = candidate.value.pairing
      val key = if (pairing == null) {
        DeviceDiscoveryProof.keyFromCode(code) ?: throw IllegalArgumentException("TV’deki uzun kodu girin.")
      } else {
        try { pairing.approve(code) } catch (e: IllegalArgumentException) {
          candidate.value.finished = true
          candidate.key.close(CloseFrame.POLICY_VALIDATION)
          throw e
        }
      }
      challenge(candidate.key, candidate.value, key)
    }
  }

  fun permits(address: String): Boolean {
    val normalized = LanAddress.normalizeIpv4String(address) ?: return false
    return pairedAddresses.values.any { it == normalized }
  }

  fun snapshot(): DiscoverySnapshot {
    val now = clock()
    val waiting = sessions.entries
      .mapNotNull { (conn, exchange) ->
        if (!conn.isOpen) return@mapNotNull null
        synchronized(exchange) {
          exchange.takeIf { it.live(now) && it.enrollment && it.id.isNotEmpty() && it.key == null && it.pairing?.ready != false }
            ?.let { it.opened to DiscoveryPeer(it.id, it.address, it.pairing != null) }
        }
      }
      .sortedByDescending { it.first }
      .map { it.second }
      .distinctBy { it.id }
    val paired = store.pairedIds().map { id ->
      DiscoveryPeer(id, pairedAddresses[id] ?: LanAddress.normalizeIpv4String(store.readVerifiedAddress(id)))
    }
    return DiscoverySnapshot(isHealthy(), error, waiting, paired)
  }

  private fun challenge(conn: WebSocket, exchange: Exchange, key: ByteArray) {
    exchange.key = key
    val fields = exchange.sequence.split('|')
    val proof = DeviceDiscoveryProof.sign(key, "server", exchange.sequence)
    val payload = buildString {
      append("{\"type\":\"challenge\",\"serverId\":")
      SubtitleMessage.appendQuoted(this, identity)
      append(",\"nonce\":")
      SubtitleMessage.appendQuoted(this, fields[3])
      append(",\"host\":")
      SubtitleMessage.appendQuoted(this, exchange.target)
      append(",\"port\":").append(subtitlePort)
      append(",\"proof\":")
      SubtitleMessage.appendQuoted(this, proof)
      append('}')
    }
    conn.send(payload)
  }

  private fun matchesPath(descriptor: String?): Boolean {
    if (descriptor.isNullOrEmpty()) return false
    val path = descriptor.substringBefore('?').trimEnd('/')
    return path == PATH
  }

  private fun evictStaleSessions(now: Long) {
    val iterator = sessions.entries.iterator()
    while (iterator.hasNext()) {
      val (conn, exchange) = iterator.next()
      val expired = !conn.isOpen || synchronized(exchange) { !exchange.live(now) }
      if (expired) {
        iterator.remove()
        synchronized(exchange) {
          exchange.key?.fill(0)
          exchange.key = null
          exchange.finished = true
        }
        runCatching { conn.close(CloseFrame.NORMAL) }
      }
    }
  }

  private fun replacePriorSessionsForTv(tvId: String, current: WebSocket) {
    val stale = mutableListOf<WebSocket>()
    val iterator = sessions.entries.iterator()
    while (iterator.hasNext()) {
      val (conn, exchange) = iterator.next()
      if (conn === current) continue
      val sameTv = synchronized(exchange) { exchange.id == tvId }
      if (sameTv) {
        iterator.remove()
        synchronized(exchange) {
          exchange.key?.fill(0)
          exchange.key = null
          exchange.finished = true
        }
        stale.add(conn)
      }
    }
    stale.forEach { runCatching { it.close(CloseFrame.NORMAL) } }
  }

  private inner class Inner(
    port: Int,
    private val latch: CountDownLatch,
    private val onBindError: (String) -> Unit,
  ) : WebSocketServer(InetSocketAddress(port), 2, listOf(Draft_6455(emptyList(), listOf(Protocol("")), 1024))) {

    init {
      connectionLostTimeout = 20
      isReuseAddr = true
    }

    override fun onStart() {
      if (server !== this || stopped) return
      started = true
      error = null
      latch.countDown()
    }

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
      val remoteIp = LanAddress.normalizeIpv4(conn.remoteSocketAddress?.address)
      val socketLocalIp = LanAddress.normalizeIpv4(conn.localSocketAddress?.address)
        ?.takeIf { it != "0.0.0.0" }
      val targetIp = socketLocalIp ?: LanAddress.normalizeIpv4String(localIpProvider())
      if (stopped || remoteIp == null || targetIp == null ||
        !LanAddress.isLocalLanIpv4(remoteIp, allowLoopback) ||
        !matchesPath(handshake.resourceDescriptor)
      ) {
        conn.close(CloseFrame.POLICY_VALIDATION)
        return
      }
      val now = clock()
      evictStaleSessions(now)
      if (sessions.size >= MAX_SESSIONS) {
        conn.close(CloseFrame.POLICY_VALIDATION)
        return
      }
      sessions[conn] = Exchange(now, remoteIp, targetIp)
    }

    override fun onMessage(conn: WebSocket, message: String) {
      synchronized(peerGate) { handle(conn, message) }
    }

    private fun handle(conn: WebSocket, message: String) {
      if (stopped || server !== this) return
      val exchange = sessions[conn] ?: return conn.close(CloseFrame.POLICY_VALIDATION)
      try {
        synchronized(exchange) {
          require(exchange.live(clock()) && message.length <= 1024)
          val packet = FlatJson.parseObject(message) ?: error("Invalid JSON")
          when (packet["type"] as? String) {
            "discover" -> {
              val version = (packet["version"] as? Number)?.toInt()
              require(exchange.sequence.isEmpty() && (version == 1 || (version == 2 && packet["pair"] == true)))
              val tv = packet["tvId"] as? String ?: error("Missing tvId")
              val nonce = packet["nonce"] as? String ?: error("Missing nonce")
              require(DeviceDiscoveryProof.validId(tv) && DeviceDiscoveryProof.validId(nonce))
              replacePriorSessionsForTv(tv, conn)
              exchange.id = tv
              exchange.sequence = listOf(
                identity,
                tv,
                nonce,
                DeviceDiscoveryProof.randomId(),
                exchange.target,
                subtitlePort,
              ).joinToString("|")
              exchange.enrollment = packet["pair"] as? Boolean ?: false
              if (version == 2) {
                val commitment = packet["commit"] as? String ?: error("Missing commitment")
                require(Regex("[0-9a-f]{64}").matches(commitment))
                val pairing = TvPairingSession(commitment)
                exchange.pairing = pairing
                val serverNonce = exchange.sequence.split('|')[3]
                conn.send("""{"type":"offer","serverId":"$identity","nonce":"$serverNonce","host":"${exchange.target}","port":$subtitlePort,"publicKey":"${pairing.publicKey}"}""")
              } else if (exchange.enrollment) {
                conn.send("{\"type\":\"pending\"}")
              } else {
                val key = store.readKey(tv) ?: return conn.close(CloseFrame.POLICY_VALIDATION)
                challenge(conn, exchange, key)
              }
            }
            "reveal" -> {
              val pairing = requireNotNull(exchange.pairing)
              require(exchange.key == null)
              pairing.reveal(exchange.id, exchange.sequence.split('|')[2],
                packet["publicKey"] as? String ?: error("Missing key"),
                packet["salt"] as? String ?: error("Missing salt"), exchange.sequence)
              conn.send("""{"type":"pending","version":2}""")
            }
            "authenticate" -> {
              val key = requireNotNull(exchange.key)
              val proof = packet["proof"] as? String ?: error("Missing proof")
              require(DeviceDiscoveryProof.verify(key, "tv", exchange.sequence, proof))
              if (exchange.enrollment) store.saveKey(exchange.id, key)
              pairedAddresses[exchange.id] = exchange.address
              runCatching { store.saveVerifiedAddress(exchange.id, exchange.address) }
              val acceptedProof = DeviceDiscoveryProof.sign(key, "accepted", exchange.sequence)
              val response = buildString {
                append("{\"type\":\"accepted\",\"proof\":")
                SubtitleMessage.appendQuoted(this, acceptedProof)
                append('}')
              }
              onPeerVerified(exchange.id, exchange.address)
              conn.send(response)
              exchange.finished = true
              key.fill(0)
              exchange.key = null
            }
            else -> error("Unknown discovery message")
          }
        }
      } catch (_: Exception) {
        synchronized(exchange) { exchange.finished = true }
        conn.close(CloseFrame.POLICY_VALIDATION)
      }
    }

    override fun onMessage(conn: WebSocket, buffer: ByteBuffer) {
      conn.close(CloseFrame.REFUSE)
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
      if (conn == null) {
        started = false
        val msg = ex.message ?: ex.javaClass.simpleName
        error = "Otomatik TV keşfi başlatılamadı. Manuel IP ve port ile bağlanabilirsiniz."
        onBindError(msg)
        latch.countDown()
      }
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
      sessions.remove(conn)?.let { exchange ->
        synchronized(exchange) {
          exchange.key?.fill(0)
          exchange.key = null
          exchange.finished = true
        }
      }
    }
  }
}

/** Minimal zero-dependency JSON parser for flat/nested discovery payloads on pure JVM. */
internal object FlatJson {
  fun parseObject(input: String): Map<String, Any?>? {
    val cursor = Cursor(input)
    cursor.skipWs()
    val value = cursor.readObject() ?: return null
    cursor.skipWs()
    return if (cursor.eof) value else null
  }

  private class Cursor(private val s: String) {
    var i = 0
    val eof get() = i >= s.length

    fun skipWs() {
      while (!eof && s[i] in " \t\r\n") i++
    }

    fun readObject(): Map<String, Any?>? {
      if (eof || s[i] != '{') return null
      i++
      val map = LinkedHashMap<String, Any?>()
      skipWs()
      if (!eof && s[i] == '}') { i++; return map }
      while (!eof) {
        skipWs()
        val key = readString() ?: return null
        skipWs()
        if (eof || s[i] != ':') return null
        i++
        skipWs()
        val value = readValue()
        if (value === INVALID) return null
        map[key] = value
        skipWs()
        if (eof) return null
        when (s[i]) {
          ',' -> i++
          '}' -> { i++; return map }
          else -> return null
        }
      }
      return null
    }

    private fun readArray(): List<Any?>? {
      if (eof || s[i] != '[') return null
      i++
      val list = ArrayList<Any?>()
      skipWs()
      if (!eof && s[i] == ']') { i++; return list }
      while (!eof) {
        skipWs()
        val value = readValue()
        if (value === INVALID) return null
        list.add(value)
        skipWs()
        if (eof) return null
        when (s[i]) {
          ',' -> i++
          ']' -> { i++; return list }
          else -> return null
        }
      }
      return null
    }

    private fun readValue(): Any? {
      if (eof) return INVALID
      return when (s[i]) {
        '"' -> readString() ?: INVALID
        '{' -> readObject() ?: INVALID
        '[' -> readArray() ?: INVALID
        't' -> if (s.startsWith("true", i)) { i += 4; true } else INVALID
        'f' -> if (s.startsWith("false", i)) { i += 5; false } else INVALID
        'n' -> if (s.startsWith("null", i)) { i += 4; null } else INVALID
        '-', in '0'..'9' -> readNumber() ?: INVALID
        else -> INVALID
      }
    }

    private fun readString(): String? {
      if (eof || s[i] != '"') return null
      i++
      val out = StringBuilder()
      while (!eof) {
        val ch = s[i++]
        when (ch) {
          '"' -> return out.toString()
          '\\' -> {
            if (eof) return null
            when (val esc = s[i++]) {
              '"', '\\', '/' -> out.append(esc)
              'b' -> out.append('\b')
              'f' -> out.append('\u000C')
              'n' -> out.append('\n')
              'r' -> out.append('\r')
              't' -> out.append('\t')
              'u' -> {
                if (i + 4 > s.length) return null
                val code = s.substring(i, i + 4).toIntOrNull(16) ?: return null
                out.append(Char(code))
                i += 4
              }
              else -> return null
            }
          }
          else -> {
            if (ch < ' ') return null
            out.append(ch)
          }
        }
      }
      return null
    }

    private fun readNumber(): Number? {
      val start = i
      if (!eof && s[i] == '-') i++
      if (eof || s[i] !in '0'..'9') return null
      while (!eof && s[i] in '0'..'9') i++
      var isFloat = false
      if (!eof && s[i] == '.') {
        isFloat = true
        i++
        if (eof || s[i] !in '0'..'9') return null
        while (!eof && s[i] in '0'..'9') i++
      }
      if (!eof && (s[i] == 'e' || s[i] == 'E')) {
        isFloat = true
        i++
        if (!eof && (s[i] == '+' || s[i] == '-')) i++
        if (eof || s[i] !in '0'..'9') return null
        while (!eof && s[i] in '0'..'9') i++
      }
      val token = s.substring(start, i)
      return if (isFloat) token.toDoubleOrNull() else token.toLongOrNull()
    }
  }

  private val INVALID = Any()
}
