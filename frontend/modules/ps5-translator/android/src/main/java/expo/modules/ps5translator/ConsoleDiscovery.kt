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

internal data class ConsoleScanResult(val consoles: List<ConsoleSighting>, val summary: String, val log: String)

internal object ConsoleDiscovery {
  fun scan(context: android.content.Context, timeoutMs: Int, target: String? = null, identity: String? = null) =
    inspect(context, timeoutMs, target, identity).consoles

  fun inspect(context: android.content.Context, timeoutMs: Int, target: String?, identity: String?): ConsoleScanResult {
    val start = android.os.SystemClock.elapsedRealtime()
    val stats = ConsoleDdp.Log()
    val found = linkedMapOf<Pair<String, String?>, ConsoleSighting>()
    val lan = NetworkUtils.lan(context)
    val deadline = timeoutMs.coerceIn(500, 3000)
    var problem: String? = null
    if (lan == null) {
      problem = "Etkin Wi-Fi veya Ethernet IPv4 ağı bulunamadı."
    } else try {
      ConsoleDdp.scan(lan.address, lan.prefix, target?.takeIf(::isConsoleIpv4), deadline,
        { socket -> lan.network.bindSocket(socket) },
        { address, message ->
          val sighting = parseConsoleSighting(message, address)
          if (sighting == null) stats.reject("Yanıt adresi geçersiz")
          else found[address to sighting.identity] = sighting
        }, stats, identity)
    } catch (e: java.io.IOException) {
      problem = "UDP keşfi tamamlanamadı: ${e.javaClass.simpleName} (${e.message.orEmpty()})"
    } catch (e: SecurityException) {
      problem = "Android yerel ağ erişimine izin vermedi."
    }
    if (lan != null && lan != NetworkUtils.lan(context)) {
      found.clear()
      problem = "Tarama sırasında ağ değişti. Yeniden arayın."
    }
    val summary = problem ?: when {
      found.isNotEmpty() -> "Bulunan PS5: " + found.values.joinToString { "${it.host} (${if (it.standby) "dinlenmede" else "açık"})" }
      stats.failedSends > 0 && stats.unicast + stats.directed + stats.broadcasts == 0 -> "Keşif paketi gönderilemedi. Ağ erişimini kontrol edin."
      stats.received > 0 -> "UDP yanıtı geldi ancak geçerli PS5 yanıtı bulunamadı."
      else -> "PS5 yanıt vermedi. Konsolun açık ve aynı yerel ağda olduğunu kontrol edin."
    }
    val details = buildString {
      appendLine("Arayüz: ${lan?.iface ?: "—"}")
      appendLine("Tablet IP: ${lan?.address?.hostAddress ?: "—"}/${lan?.prefix ?: "—"}")
      if (lan != null) {
        val mask = (0xffffffffL shl (32 - lan.prefix)) and 0xffffffffL
        appendLine("Alt ağ maskesi: " + listOf(24, 16, 8, 0).joinToString(".") { ((mask ushr it) and 255).toString() })
      }
      appendLine("Kayıtlı hedef: ${target ?: "—"} · Unicast kapsamı: yerel alt ağda en fazla bir /24")
      appendLine(stats.describe())
      appendLine("Süre: ${android.os.SystemClock.elapsedRealtime() - start} ms · tarama sınırı: $deadline ms")
      append("Sonuç: $summary")
    }
    return ConsoleScanResult(if (problem == null) found.values.toList() else emptyList(), summary, details)
  }
}
