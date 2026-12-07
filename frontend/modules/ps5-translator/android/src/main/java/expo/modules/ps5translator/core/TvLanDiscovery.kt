package expo.modules.ps5translator.core

import java.util.Locale

internal data class SamsungTvSighting(
  val ip: String,
  val identity: String?,
  val name: String?,
  val model: String?,
  val os: String?,
)

/**
 * Pure-JVM parsers for Samsung Tizen TV SSDP M-SEARCH replies and `:8001/api/v2/` device metadata.
 * Used to track a manually-filtered Samsung TV (e.g. UE65NU7100 / Tizen 4.0) across DHCP IP changes.
 */
internal object TvLanDiscovery {
  fun parseSsdpResponse(raw: String, sourceAddress: String): SamsungTvSighting? {
    val ip = LanAddress.normalizeIpv4String(sourceAddress) ?: return null
    if (!LanAddress.isLocalLanIpv4(ip, allowLoopback = true)) return null
    val lines = raw.lineSequence().toList()
    val statusLine = lines.firstOrNull()?.trim().orEmpty()
    if (!statusLine.startsWith("HTTP/1.", ignoreCase = true) || !statusLine.contains("200")) return null
    fun header(name: String): String? = lines.firstOrNull { line ->
      val idx = line.indexOf(':')
      idx > 0 && line.substring(0, idx).trim().equals(name, ignoreCase = true)
    }?.substringAfter(':')?.trim()

    val server = header("SERVER").orEmpty()
    val st = header("ST").orEmpty()
    val usn = header("USN").orEmpty()
    val location = header("LOCATION").orEmpty()
    val combined = "$server $st $usn $location".lowercase(Locale.ROOT)
    val looksSamsungOrDial = combined.contains("samsung") || combined.contains("tizen") ||
      combined.contains("dial-multiscreen-org") || combined.contains(":8001/") || combined.contains(":7678/")
    if (!looksSamsungOrDial) return null

    val uuid = extractUuid(usn)
    val identity = uuid?.let { "ssdp:$it" }
    return SamsungTvSighting(
      ip = ip,
      identity = identity,
      name = null,
      model = null,
      os = if (combined.contains("tizen")) "Tizen" else null,
    )
  }

  @Suppress("UNCHECKED_CAST")
  fun parseSamsungApiV2(json: String, sourceAddress: String): SamsungTvSighting? {
    val ip = LanAddress.normalizeIpv4String(sourceAddress) ?: return null
    val root = FlatJson.parseObject(json) ?: return null
    val device = root["device"] as? Map<String, Any?> ?: root
    val os = (device["OS"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val model = (device["modelName"] as? String ?: device["model"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val name = (device["name"] as? String ?: root["name"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val rawMac = normalizeMac(device["wifiMac"] as? String)
    val rawId = normalizeDeviceId(device["id"] as? String ?: root["id"] as? String)
    val identity = when {
      rawMac != null -> "mac:$rawMac"
      rawId != null -> "id:$rawId"
      else -> null
    }
    if (identity == null && os == null && model == null) return null
    return SamsungTvSighting(ip = ip, identity = identity, name = name, model = model, os = os)
  }

  /**
   * Finds the current IP of a previously known Samsung TV when its DHCP address changes.
   * Only matches when a stable hardware identity matches (never guesses blindly).
   */
  fun resolveMovedTvIp(
    sightings: List<SamsungTvSighting>,
    knownIdentity: String?,
    previousIp: String?,
  ): String? {
    val id = knownIdentity?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
    val matching = sightings.filter { it.identity?.lowercase(Locale.ROOT) == id }
    if (matching.isEmpty()) return null
    val prev = LanAddress.normalizeIpv4String(previousIp)
    return (matching.firstOrNull { it.ip == prev } ?: matching.first()).ip
  }

  private fun extractUuid(usn: String): String? {
    val match = Regex("uuid:([0-9a-fA-F-]+)").find(usn) ?: return null
    return match.groupValues[1].lowercase(Locale.ROOT).takeIf { it.length >= 8 }
  }

  private fun normalizeMac(value: String?): String? {
    val cleaned = value?.trim()?.lowercase(Locale.ROOT)?.replace(":", "")?.replace("-", "") ?: return null
    if (!Regex("[0-9a-f]{12}").matches(cleaned)) return null
    if (cleaned == "000000000000" || cleaned == "ffffffffffff") return null
    return cleaned
  }

  private fun normalizeDeviceId(value: String?): String? {
    val cleaned = value?.trim()?.lowercase(Locale.ROOT) ?: return null
    val uuid = extractUuid(cleaned)
    if (uuid != null) return uuid
    return cleaned.takeIf { it.length in 8..128 && it != "unknown" }
  }
}
