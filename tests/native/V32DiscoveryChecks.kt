import expo.modules.ps5translator.core.DeviceDiscoveryProof
import expo.modules.ps5translator.core.OverlayMessage
import expo.modules.ps5translator.core.OverlayBox
import expo.modules.ps5translator.core.FrameRect
import expo.modules.ps5translator.core.FlatJson
import expo.modules.ps5translator.core.LanAddress
import expo.modules.ps5translator.core.SubtitleServerCore
import expo.modules.ps5translator.core.TvDiscoveryCore
import expo.modules.ps5translator.core.TvLanDiscovery
import expo.modules.ps5translator.core.TvPairingStore
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

private class MemoryPairingStore(override val identity: String = DeviceDiscoveryProof.randomId()) : TvPairingStore {
  private val keys = ConcurrentHashMap<String, ByteArray>()
  private val addresses = ConcurrentHashMap<String, String>()
  override fun pairedIds(): List<String> = keys.keys().toList().sorted()
  override fun readKey(id: String): ByteArray? = keys[id]?.copyOf()
  override fun saveKey(id: String, key: ByteArray) { keys[id] = key.copyOf() }
  override fun removePeer(id: String) { keys.remove(id)?.fill(0); addresses.remove(id) }
  override fun readVerifiedAddress(id: String): String? = addresses[id]
  override fun saveVerifiedAddress(id: String, address: String) { addresses[id] = address }
}

private class TestWsClient(url: String) : WebSocketClient(URI(url)) {
  val messages = LinkedBlockingQueue<String>()
  @Volatile var opened = false
  @Volatile var closedCode: Int? = null

  override fun onOpen(handshakedata: ServerHandshake?) { opened = true }
  override fun onMessage(message: String) { messages.offer(message) }
  override fun onClose(code: Int, reason: String?, remote: Boolean) { closedCode = code }
  override fun onError(ex: Exception?) {}

  fun awaitMessage(timeoutMs: Long = 3000): String =
    messages.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: error("Timed out waiting for WebSocket message")
}

private fun freePort(): Int = ServerSocket(0).use { it.localPort }

private fun waitUntil(timeoutMs: Long = 3000, predicate: () -> Boolean) {
  val deadline = System.currentTimeMillis() + timeoutMs
  while (System.currentTimeMillis() < deadline) {
    if (predicate()) return
    Thread.sleep(20)
  }
  error("Condition was not met within ${timeoutMs}ms")
}

fun checksV32Discovery() {
  checkShortPairing()
  checkTvModeHandoff()
  checkPhoneLease()
  // 1. Existing HMAC-SHA256 vector & tamper resistance
  val key = checkNotNull(DeviceDiscoveryProof.keyFromCode("0011-2233-4455-6677-8899-AABB-CCDD-EEFF"))
  val other = checkNotNull(DeviceDiscoveryProof.keyFromCode("11112233445566778899aabbccddeeff"))
  check(DeviceDiscoveryProof.keyFromCode("0011") == null)
  val fields = listOf(
    "fedcba9876543210fedcba9876543210", "0123456789abcdef0123456789abcdef", "0".repeat(32), "f".repeat(32),
    "192.168.1.15", "8787",
  )
  val exchange = fields.joinToString("|")
  val proof = "83c0fa157bc807491f187971377e5a078080d6d04bf6380d2d2d98449ffdb41a"
  check(DeviceDiscoveryProof.sign(key, "server", exchange) == proof)
  check(DeviceDiscoveryProof.verify(key, "server", exchange, proof))
  check(!DeviceDiscoveryProof.verify(other, "server", exchange, proof))
  check(!DeviceDiscoveryProof.verify(key, "accepted", exchange, proof))
  check(!DeviceDiscoveryProof.verify(key, "server", exchange.replace("192.168.1.15", "192.168.1.19"), proof))
  check(!DeviceDiscoveryProof.verify(key, "server", exchange.replace(fields[2], "a".repeat(32)), proof))
  check(!DeviceDiscoveryProof.verify(key, "server", exchange.replace("8787", "9090"), proof))
  check(DeviceDiscoveryProof.validId(DeviceDiscoveryProof.randomId()))

  // 2. IPv4 & IPv4-mapped IPv6 normalization
  check(LanAddress.normalizeIpv4String("192.168.1.42") == "192.168.1.42")
  check(LanAddress.normalizeIpv4String("::ffff:192.168.1.50") == "192.168.1.50")
  check(LanAddress.normalizeIpv4String("::FFFF:10.0.0.5") == "10.0.0.5")
  check(LanAddress.normalizeIpv4String("[::ffff:172.16.4.9]") == "172.16.4.9")
  check(LanAddress.normalizeIpv4String("::ffff:192.168.1.50%wlan0") == "192.168.1.50")
  check(LanAddress.normalizeIpv4String("192.168.01.5") == null)
  check(LanAddress.normalizeIpv4String("256.1.1.1") == null)
  val mappedBytes = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 192.toByte(), 168.toByte(), 1, 77)
  check(LanAddress.normalizeIpv4(InetAddress.getByAddress(mappedBytes)) == "192.168.1.77")
  check(LanAddress.isLocalLanIpv4("192.168.1.50"))
  check(LanAddress.isLocalLanIpv4("10.0.0.2"))
  check(LanAddress.isLocalLanIpv4("172.16.0.1"))
  check(LanAddress.isLocalLanIpv4("172.31.255.254"))
  check(LanAddress.isLocalLanIpv4("169.254.12.3"))
  check(!LanAddress.isLocalLanIpv4("172.32.0.1"))
  check(!LanAddress.isLocalLanIpv4("8.8.8.8"))
  check(!LanAddress.isLocalLanIpv4("127.0.0.1", allowLoopback = false))
  check(LanAddress.isLocalLanIpv4("127.0.0.1", allowLoopback = true))
  check(LanAddress.sameSubnet24("192.168.1.10", "192.168.1.55"))
  check(!LanAddress.sameSubnet24("192.168.1.10", "192.168.2.55"))

  // 3. Samsung UE65NU7100 SSDP & :8001/api/v2/ parsing and moved-IP resolution
  val ssdp = """
    HTTP/1.1 200 OK
    CACHE-CONTROL: max-age=1800
    LOCATION: http://192.168.1.88:7678/nservice/
    SERVER: SHP, UPnP/1.0, Samsung UPnP SDK/1.0
    ST: urn:dial-multiscreen-org:service:dial:1
    USN: uuid:12345678-abcd-ef01-2345-6789abcdef01::urn:dial-multiscreen-org:service:dial:1
  """.trimIndent()
  val ssdpSighting = checkNotNull(TvLanDiscovery.parseSsdpResponse(ssdp, "::ffff:192.168.1.88"))
  check(ssdpSighting.ip == "192.168.1.88")
  check(ssdpSighting.identity == "ssdp:12345678-abcd-ef01-2345-6789abcdef01")
  check(TvLanDiscovery.parseSsdpResponse("HTTP/1.1 200 OK\r\nSERVER: GenericRouter/1.0\r\nST: upnp:rootdevice\r\n", "192.168.1.1") == null)

  val apiV2 = """
    {
      "device": {
        "OS": "Tizen",
        "id": "uuid:12345678-abcd-ef01-2345-6789abcdef01",
        "modelName": "UE65NU7100",
        "name": "[TV] Samsung 7 Series (65)",
        "wifiMac": "AA:BB:CC:DD:EE:FF",
        "ip": "192.168.1.88"
      },
      "isSupport": "{\"DMP_DRM_PLAYREADY\":\"true\"}"
    }
  """.trimIndent()
  val apiSighting = checkNotNull(TvLanDiscovery.parseSamsungApiV2(apiV2, "192.168.1.88"))
  check(apiSighting.identity == "mac:aabbccddeeff")
  check(apiSighting.model == "UE65NU7100" && apiSighting.os == "Tizen")
  check(TvLanDiscovery.resolveMovedTvIp(listOf(apiSighting), "mac:aabbccddeeff", "192.168.1.50") == "192.168.1.88")
  check(TvLanDiscovery.resolveMovedTvIp(listOf(apiSighting), "mac:001122334455", "192.168.1.50") == null)

  // 4. End-to-end TCP WebSocket pairing, rediscovery, restart persistence, and IP-change recovery
  val store = MemoryPairingStore()
  var nowMs = 1_000L
  val subtitlePort = freePort()
  val discoveryPort = freePort()
  val verifiedLog = CopyOnWriteArrayList<Pair<String, String>>()
  val discovery = TvDiscoveryCore(
    store = store,
    subtitlePort = subtitlePort,
    discoveryPort = discoveryPort,
    allowLoopback = true,
    clock = { nowMs },
    localIpProvider = { "127.0.0.1" },
    onPeerVerified = { id, ip -> verifiedLog.add(id to ip) },
  )
  check(discovery.start(3000) == null)
  check(discovery.isHealthy())

  val tvId = DeviceDiscoveryProof.randomId()
  val pairingCode = "0011-2233-4455-6677-8899-AABB-CCDD-EEFF"
  val pairingKey = checkNotNull(DeviceDiscoveryProof.keyFromCode(pairingCode))

  try {
    // 4a. Stale enrollment session is replaced when TV retries; approve() hits the newest socket
    val staleClient = TestWsClient("ws://127.0.0.1:$discoveryPort/ps5-discovery")
    check(staleClient.connectBlocking(3, TimeUnit.SECONDS))
    staleClient.send("""{"type":"discover","version":1,"tvId":"$tvId","nonce":"${DeviceDiscoveryProof.randomId()}","pair":true}""")
    check(FlatJson.parseObject(staleClient.awaitMessage())?.get("type") == "pending")
    nowMs += 500L

    val liveClient = TestWsClient("ws://127.0.0.1:$discoveryPort/ps5-discovery")
    check(liveClient.connectBlocking(3, TimeUnit.SECONDS))
    val tvNonce = DeviceDiscoveryProof.randomId()
    liveClient.send("""{"type":"discover","version":1,"tvId":"$tvId","nonce":"$tvNonce","pair":true}""")
    check(FlatJson.parseObject(liveClient.awaitMessage())?.get("type") == "pending")
    waitUntil { staleClient.closedCode != null }
    waitUntil { discovery.snapshot().waiting.any { it.id == tvId } }

    discovery.approve(tvId, pairingCode)
    val challenge = checkNotNull(FlatJson.parseObject(liveClient.awaitMessage()))
    check(challenge["type"] == "challenge")
    check(challenge["host"] == "127.0.0.1")
    check((challenge["port"] as Number).toInt() == subtitlePort)
    val serverId = challenge["serverId"] as String
    val serverNonce = challenge["nonce"] as String
    val seq = listOf(serverId, tvId, tvNonce, serverNonce, "127.0.0.1", subtitlePort).joinToString("|")
    check(DeviceDiscoveryProof.verify(pairingKey, "server", seq, challenge["proof"] as String))

    val tvProof = DeviceDiscoveryProof.sign(pairingKey, "tv", seq)
    liveClient.send("""{"type":"authenticate","proof":"$tvProof"}""")
    val accepted = checkNotNull(FlatJson.parseObject(liveClient.awaitMessage()))
    check(accepted["type"] == "accepted")
    check(DeviceDiscoveryProof.verify(pairingKey, "accepted", seq, accepted["proof"] as String))
    liveClient.closeBlocking()
    staleClient.close()

    check(discovery.permits("127.0.0.1"))
    waitUntil { verifiedLog.lastOrNull() == (tvId to "127.0.0.1") }
    check(store.readVerifiedAddress(tvId) == "127.0.0.1")

    // 4b. Simulate >20s elapsed + full Android service restart with same persisted store
    nowMs += 120_000L
    discovery.shutdown()
    check(!discovery.isHealthy())

    val restartedDiscovery = TvDiscoveryCore(
      store = store,
      subtitlePort = subtitlePort,
      discoveryPort = discoveryPort,
      allowLoopback = true,
      clock = { nowMs },
      localIpProvider = { "127.0.0.1" },
    )
    check(restartedDiscovery.start(3000) == null)
    try {
      // Persisted addresses remain visible, but require fresh proof after restart.
      check(!restartedDiscovery.permits("127.0.0.1"))
      check(!restartedDiscovery.permits("::ffff:127.0.0.1"))
      check(!restartedDiscovery.permits("192.168.1.99"))
      check(restartedDiscovery.snapshot().paired.single().let { it.id == tvId && it.ip == "127.0.0.1" })

      val impostor = TestWsClient("ws://127.0.0.1:$discoveryPort/ps5-discovery")
      check(impostor.connectBlocking(3, TimeUnit.SECONDS))
      impostor.send("""{"type":"discover","version":1,"tvId":"$tvId","nonce":"${DeviceDiscoveryProof.randomId()}","pair":false}""")
      check(FlatJson.parseObject(impostor.awaitMessage())?.get("type") == "challenge")
      impostor.send("""{"type":"authenticate","proof":"${"0".repeat(64)}"}""")
      waitUntil { impostor.closedCode != null }
      check(!restartedDiscovery.permits("127.0.0.1"))

      // Rediscovery without manual re-pairing (pair=false) succeeds immediately
      val rediscover = TestWsClient("ws://127.0.0.1:$discoveryPort/ps5-discovery")
      check(rediscover.connectBlocking(3, TimeUnit.SECONDS))
      val nonce2 = DeviceDiscoveryProof.randomId()
      rediscover.send("""{"type":"discover","version":1,"tvId":"$tvId","nonce":"$nonce2","pair":false}""")
      val ch2 = checkNotNull(FlatJson.parseObject(rediscover.awaitMessage()))
      check(ch2["type"] == "challenge" && ch2["serverId"] == serverId && ch2["host"] == "127.0.0.1")
      val seq2 = listOf(serverId, tvId, nonce2, ch2["nonce"] as String, "127.0.0.1", subtitlePort).joinToString("|")
      check(DeviceDiscoveryProof.verify(pairingKey, "server", seq2, ch2["proof"] as String))
      rediscover.send("""{"type":"authenticate","proof":"${DeviceDiscoveryProof.sign(pairingKey, "tv", seq2)}"}""")
      val acc2 = checkNotNull(FlatJson.parseObject(rediscover.awaitMessage()))
      check(acc2["type"] == "accepted" && DeviceDiscoveryProof.verify(pairingKey, "accepted", seq2, acc2["proof"] as String))
      rediscover.closeBlocking()

      // SubtitleServerCore with stale manual allowedIp accepts the verified paired TV and delivers subtitles
      val subtitleServer = SubtitleServerCore(
        onChange = {},
        authenticatedPeer = { ip -> restartedDiscovery.permits(ip) },
      )
      check(subtitleServer.start(subtitlePort, "192.168.1.50") == null)
      try {
        val tvSocket = TestWsClient("ws://127.0.0.1:$subtitlePort")
        check(tvSocket.connectBlocking(3, TimeUnit.SECONDS))
        waitUntil { subtitleServer.clientCount() == 1 }
        subtitleServer.send("Otomatik yeniden bağlantı başarılı")
        check(tvSocket.awaitMessage().contains("Otomatik yeniden bağlantı başarılı"))

        // Same local IP keeps the TV connected; changed local IP drops stale socket immediately
        check(subtitleServer.disconnectClientsNotOn("127.0.0.1") == 0)
        check(subtitleServer.clientCount() == 1)
        check(subtitleServer.disconnectClientsNotOn("192.168.1.99") == 1)
        check(subtitleServer.clientCount() == 0)
        waitUntil { tvSocket.closedCode != null }
        tvSocket.close()

        // Manual IP fallback still works without discovery when allowedIp is cleared
        subtitleServer.setAllowedIp(null)
        val manualClient = TestWsClient("ws://127.0.0.1:$subtitlePort")
        check(manualClient.connectBlocking(3, TimeUnit.SECONDS))
        waitUntil { subtitleServer.clientCount() == 1 }
        check(manualClient.awaitMessage().contains("Otomatik yeniden bağlantı başarılı"))
        subtitleServer.send("Manuel IP yedek testi", force = true)
        check(manualClient.awaitMessage().contains("Manuel IP yedek testi"))
        manualClient.closeBlocking()
      } finally {
        subtitleServer.stop()
      }

      val other = DeviceDiscoveryProof.randomId()
      store.saveKey(other, pairingKey)
      store.saveVerifiedAddress(other, "192.168.1.16")
      val endpoint = "ws://127.0.0.1:$discoveryPort/ps5-discovery"
      fun begin(pair: Boolean, nonce: String) = TestWsClient(endpoint).also {
        check(it.connectBlocking(3, TimeUnit.SECONDS))
        it.send("""{"type":"discover","version":1,"tvId":"$tvId","nonce":"$nonce","pair":$pair}""")
      }
      val outstanding = begin(false, DeviceDiscoveryProof.randomId())
      check(outstanding.awaitMessage().contains("challenge"))
      restartedDiscovery.forget(tvId)
      waitUntil { outstanding.closedCode != null }
      check(!restartedDiscovery.permits("127.0.0.1"))
      check(store.readKey(tvId)==null && store.readVerifiedAddress(tvId)==null)
      check(store.readKey(other)!!.contentEquals(pairingKey) && store.readVerifiedAddress(other)=="192.168.1.16")
      check(restartedDiscovery.snapshot().paired.single().id == other)
      val denied = begin(false,DeviceDiscoveryProof.randomId())
      waitUntil { denied.closedCode != null }
      check(denied.messages.isEmpty())
      val freshNonce = DeviceDiscoveryProof.randomId()
      val fresh = begin(true, freshNonce)
      check(fresh.awaitMessage().contains("pending"))
      restartedDiscovery.approve(tvId,pairingCode)
      val offer = checkNotNull(FlatJson.parseObject(fresh.awaitMessage()))
      val sequence = listOf(serverId,tvId,freshNonce,offer["nonce"],"127.0.0.1",subtitlePort).joinToString("|")
      fresh.send("""{"type":"authenticate","proof":"${DeviceDiscoveryProof.sign(pairingKey,"tv",sequence)}"}""")
      check(fresh.awaitMessage().contains("accepted"))
      check(restartedDiscovery.snapshot().paired.count { it.id == tvId } == 1)
      fresh.closeBlocking()
      println("TV removal: outstanding proof closed, old reconnect denied, other preserved, pair again passed")
    } finally {
      restartedDiscovery.shutdown()
    }
  } finally {
    discovery.shutdown()
  }
}

private fun checkTvModeHandoff() {
  val ip = "127.0.0.1"
  val port = freePort()
  val grant = java.util.concurrent.atomic.AtomicBoolean(false)
  var manual = true
  val server = SubtitleServerCore(onChange = {}, strictFilter = true,
    authenticatedPeer = { manual || grant.compareAndSet(true, false) })
  server.setAllowedIp(ip)
  check(server.start(port, ip) == null)
  fun connect() = TestWsClient("ws://$ip:$port").also { it.connectBlocking(3, TimeUnit.SECONDS) }
  try {
    val existing = connect()
    waitUntil { server.clientCount() == 1 }
    manual = false
    server.setAllowedIp(null, keepConnectedIp = ip)
    check(server.clientCount() == 1 && server.snapshot().allowedIp == null)
    server.send("manuel oturum sürüyor")
    check(existing.awaitMessage().contains("manuel oturum sürüyor"))
    val unverified = connect()
    waitUntil { unverified.closedCode == 1008 }
    check(server.clientCount() == 1)
    existing.closeBlocking()
    waitUntil { server.clientCount() == 0 }
    grant.set(true)
    server.setAllowedIp(ip)
    val verified = connect()
    waitUntil { server.clientCount() == 1 }
    manual = true
    server.setAllowedIp(ip)
    check(server.clientCount() == 1)
    server.setAllowedIp("192.168.1.4")
    waitUntil { verified.closedCode != null }
    check(server.clientCount() == 0)
  } finally { server.stop() }
}

private fun checkShortPairing() {
  val curve = org.whispersystems.curve25519.Curve25519.getInstance("java")
  val tv = curve.generateKeyPair()
  fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
  val publicKey = hex(tv.publicKey)
  val id = DeviceDiscoveryProof.randomId()
  val nonce = DeviceDiscoveryProof.randomId()
  val salt = DeviceDiscoveryProof.randomId()
  val commitment = hex(java.security.MessageDigest.getInstance("SHA-256")
    .digest("ps5-tv-pair-v2|$id|$nonce|$publicKey|$salt".toByteArray()))
  val session = expo.modules.ps5translator.core.TvPairingSession(commitment)
  val sequence = "server|$id|$nonce|serverNonce|192.168.1.3|8787"
  check(runCatching { session.reveal(id, nonce, publicKey, "0".repeat(32), sequence) }.isFailure)
  session.reveal(id, nonce, publicKey, salt, sequence)
  val serverKey = session.publicKey.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
  val shared = curve.calculateAgreement(serverKey, tv.privateKey)
  val ctx = "$sequence|$commitment|${session.publicKey}|$publicKey|$salt"
  val code = (DeviceDiscoveryProof.sign(shared,"pair-code",ctx).take(12).toLong(16) % 1000000).toString().padStart(6,'0')
  check(hex(session.approve(code)) == DeviceDiscoveryProof.sign(shared,"pair-key",ctx).take(32))
  check(runCatching { session.approve(code) }.isFailure)
}

fun runPairingInteropServer() {
  val core = TvDiscoveryCore(MemoryPairingStore(), 8787, discoveryPort = 0)
  check(core.start() == null)
  println(core.boundPort())
  try {
    generateSequence(::readLine).forEach { code ->
      val tv = core.snapshot().waiting.single()
      check(tv.numeric)
      try { core.approve(tv.id, code) } catch (_: IllegalArgumentException) { /* The wrong-code test. */ }
    }
  } finally { core.shutdown() }
}


private fun checkPhoneLease() {
  val server = SubtitleServerCore(onChange = {}, strictFilter = true, authenticatedPeer = { true })
  val port = freePort()
  val ip = "127.0.0.1"
  // Strict mode intentionally ignores the startup address. Production
  // applies the verified peer filter separately in ServerController.
  server.setAllowedIp(ip)
  check(server.start(port, ip) == null)
  try {
    val socket = TestWsClient("ws://$ip:$port")
    check(socket.connectBlocking(3,TimeUnit.SECONDS))
    waitUntil { server.clientCount() == 1 }
    socket.send("""{"type":"hello","subtitleVersion":3}""")
    waitUntil { server.overlayClientCount() == 1 }
    val snap = OverlayMessage(1280,720,(1..5).map { i ->
      OverlayBox(i.toLong(),"Mesaj $i",FrameRect(.4,.1*i,.15,.07),14000)
    },phone=true)
    check(server.sendOverlay(snap)==1 && socket.awaitMessage()==snap.encode())
    check(server.sendOverlay(snap)==1 && socket.awaitMessage()==snap.encode()) // legacy
    socket.send("""{"type":"phoneLease"}""")
    repeat(12) {
      socket.send("""{"type":"ping"}""")
      val pong = socket.awaitMessage()
      check(pong.contains("\"phoneCount\":5") && !pong.contains("blocks"))
      check(server.sendOverlay(snap)==0)
    }
    socket.send("""{"type":"phoneSync"}""")
    check(socket.awaitMessage()==snap.encode())
    server.setAllowedIp(null, invalidateClients=true)
    waitUntil { socket.closedCode != null }
    check(server.clientCount()==0 && server.overlayClientCount()==0)
    println("Phone lease: legacy, 12 pongs, no duplicate payload, resync, active disconnect passed")
  } finally { server.stop() }
}
