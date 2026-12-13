package expo.modules.ps5translator

import java.util.Locale

internal data class ConsoleSighting(val host: String, val name: String, val identity: String?, val standby: Boolean)

private val hardwareId = Regex("[0-9a-f]{12}")

internal fun normalizeConsoleIdentity(value: String?): String? = value?.trim()?.lowercase(Locale.ROOT)?.takeIf {
  hardwareId.matches(it) && it != "000000000000" && it != "ffffffffffff"
}

internal fun parseConsoleSighting(message: String, address: String): ConsoleSighting? {
  if (!isConsoleIpv4(address)) return null
  val reply = ConsoleDdp.parse(message) ?: return null
  return ConsoleSighting(address, reply.name, normalizeConsoleIdentity(reply.identity), reply.standby)
}

internal fun matchingConsoleAddress(sightings: List<ConsoleSighting>, identity: String, previous: String): String? {
  val matching = sightings.filter { it.identity == identity }
  return (matching.firstOrNull { it.host == previous && !it.standby }
    ?: matching.firstOrNull { !it.standby }
    ?: matching.firstOrNull { it.host == previous }
    ?: matching.firstOrNull())?.host
}

internal object ConsoleDiscovery {
  fun scan(context: android.content.Context, timeoutMs: Int, target: String? = null): List<ConsoleSighting> {
    val lan = NetworkUtils.lan(context) ?: return emptyList()
    val found = linkedMapOf<Pair<String, String?>, ConsoleSighting>()
    try {
      ConsoleDdp.scan(lan.address, lan.prefix, target?.takeIf(::isConsoleIpv4), timeoutMs.coerceIn(500, 3000),
        { socket -> lan.network.bindSocket(socket) },
        { address, message ->
          parseConsoleSighting(message, address)?.let { found[address to it.identity] = it }
        })
    } catch (error: java.io.IOException) {
      if (NetworkUtils.lan(context) != lan) return emptyList()
      android.util.Log.w("ConsoleDiscovery", "PS5 UDP discovery failed", error)
      throw error
    }
    if (NetworkUtils.lan(context) != lan) return emptyList()
    android.util.Log.d("ConsoleDiscovery", "DDP ready=${found.values.count { !it.standby }} standby=${found.values.count { it.standby }}")
    return found.values.toList()
  }
}
