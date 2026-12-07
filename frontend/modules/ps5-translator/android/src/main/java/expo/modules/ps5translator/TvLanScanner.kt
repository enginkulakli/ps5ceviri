package expo.modules.ps5translator

import android.content.Context
import android.net.wifi.WifiManager
import expo.modules.ps5translator.core.LanAddress
import expo.modules.ps5translator.core.SamsungTvSighting
import expo.modules.ps5translator.core.TvLanDiscovery
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Lightweight active LAN scanner for Samsung Tizen TVs (UE65NU7100 / Tizen 4.0).
 * Combines SSDP M-SEARCH with Samsung's local `:8001/api/v2/` metadata endpoint so Android can
 * recognize a known TV by hardware identity (`wifiMac` / `device.id` / SSDP UUID) if its DHCP IP
 * changes while an IP allow-list is configured.
 */
internal object TvLanScanner {
  private const val SSDP_ADDRESS = "239.255.255.250"
  private const val SSDP_PORT = 1900

  private val searchTargets = listOf(
    "urn:dial-multiscreen-org:service:dial:1",
    "urn:samsung.com:device:RemoteControlReceiver:1",
  )

  fun inspectHost(ip: String, timeoutMs: Int = 900): SamsungTvSighting? {
    val normalized = LanAddress.normalizeIpv4String(ip) ?: return null
    if (!LanAddress.isLocalLanIpv4(normalized)) return null
    val conn = (URL("http://$normalized:8001/api/v2/").openConnection() as? HttpURLConnection) ?: return null
    return try {
      conn.connectTimeout = timeoutMs
      conn.readTimeout = timeoutMs
      conn.requestMethod = "GET"
      conn.useCaches = false
      if (conn.responseCode !in 200..299) return null
      val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
        val buffer = CharArray(8192)
        val n = reader.read(buffer)
        if (n > 0) String(buffer, 0, n) else ""
      }
      TvLanDiscovery.parseSamsungApiV2(body, normalized)
    } catch (_: Throwable) {
      null
    } finally {
      runCatching { conn.disconnect() }
    }
  }

  fun scan(context: Context, timeoutMs: Int = 1800, candidateIps: Collection<String> = emptyList()): List<SamsungTvSighting> {
    val byIp = LinkedHashMap<String, SamsungTvSighting>()
    val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    val multicastLock = runCatching {
      wifiManager?.createMulticastLock("ps5translator:tv-ssdp")?.apply {
        setReferenceCounted(false)
        acquire()
      }
    }.getOrNull()

    try {
      val group = InetAddress.getByName(SSDP_ADDRESS)
      val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceIn(500, 4000).toLong())
      DatagramSocket().use { socket ->
        socket.reuseAddress = true
        for (st in searchTargets) {
          val payload = buildString {
            append("M-SEARCH * HTTP/1.1\r\n")
            append("HOST: $SSDP_ADDRESS:$SSDP_PORT\r\n")
            append("MAN: \"ssdp:discover\"\r\n")
            append("MX: 1\r\n")
            append("ST: $st\r\n\r\n")
          }.toByteArray(Charsets.US_ASCII)
          runCatching { socket.send(DatagramPacket(payload, payload.size, group, SSDP_PORT)) }
        }
        val buf = ByteArray(4096)
        while (System.nanoTime() < deadline) {
          val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
          if (remainingMs <= 0) break
          socket.soTimeout = remainingMs.coerceIn(1, 250).toInt()
          val packet = DatagramPacket(buf, buf.size)
          try {
            socket.receive(packet)
          } catch (_: SocketTimeoutException) {
            continue
          }
          val sourceIp = LanAddress.normalizeIpv4(packet.address) ?: continue
          val response = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
          val sighting = TvLanDiscovery.parseSsdpResponse(response, sourceIp) ?: continue
          if (sourceIp !in byIp || byIp[sourceIp]?.identity == null) {
            byIp[sourceIp] = sighting
          }
        }
      }
    } catch (_: Throwable) {
      // Router or OS may block multicast; candidate unicast probes below still run.
    } finally {
      runCatching { if (multicastLock?.isHeld == true) multicastLock.release() }
    }

    val targetsToEnrich = LinkedHashSet<String>()
    targetsToEnrich.addAll(byIp.keys)
    candidateIps.mapNotNullTo(targetsToEnrich) { LanAddress.normalizeIpv4String(it) }
    for (ip in targetsToEnrich) {
      val detailed = inspectHost(ip) ?: continue
      val existing = byIp[ip]
      byIp[ip] = detailed.copy(identity = detailed.identity ?: existing?.identity)
    }
    return byIp.values.toList()
  }
}
