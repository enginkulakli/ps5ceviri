package expo.modules.ps5translator

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import expo.modules.ps5translator.core.LanAddress
import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {
  /** IPv4 address of the active Wi-Fi (or Ethernet) LAN network, excluding VPN tunnels. */
  fun localIpv4(context: Context): String? {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val candidates = buildList {
      cm.activeNetwork?.let { add(it) }
      @Suppress("DEPRECATION")
      addAll(cm.allNetworks)
    }.distinct()
    var fallbackPublic: String? = null
    for (n in candidates) {
      val caps = cm.getNetworkCapabilities(n) ?: continue
      if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
      val lan = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
      if (!lan) continue
      val lp = cm.getLinkProperties(n) ?: continue
      val ips = lp.linkAddresses.mapNotNull { la ->
        val addr = la.address
        if (addr is Inet4Address && !addr.isLoopbackAddress) addr.hostAddress else null
      }
      val privateIp = ips.firstOrNull { LanAddress.isLocalLanIpv4(it) }
      if (privateIp != null) return privateIp
      if (fallbackPublic == null && ips.isNotEmpty()) fallbackPublic = ips.first()
    }
    if (fallbackPublic != null) return fallbackPublic
    return fallbackInterfaceIpv4()
  }

  /** True if any connected non-VPN Wi-Fi or Ethernet interface is available (even when cellular/VPN is default). */
  fun isOnWifi(context: Context): Boolean {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val candidates = buildList {
      cm.activeNetwork?.let { add(it) }
      @Suppress("DEPRECATION")
      addAll(cm.allNetworks)
    }.distinct()
    for (n in candidates) {
      val caps = cm.getNetworkCapabilities(n) ?: continue
      if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
      if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
        val lp = cm.getLinkProperties(n)
        val hasIpv4 = lp?.linkAddresses?.any { it.address is Inet4Address && !it.address.isLoopbackAddress } == true
        if (hasIpv4 || n == cm.activeNetwork) return true
      }
    }
    return fallbackInterfaceIpv4() != null
  }

  private fun fallbackInterfaceIpv4(): String? = runCatching {
    val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
    val preferred = listOf("wlan", "eth", "ap", "swlan")
    val excluded = listOf("tun", "tap", "ppp", "rmnet", "ccmni", "v4-rmnet", "dummy", "lo")
    var secondary: String? = null
    for (iface in ifaces) {
      if (!iface.isUp || iface.isLoopback) continue
      val name = iface.name.lowercase()
      if (excluded.any { name.startsWith(it) }) continue
      val ip = iface.inetAddresses?.toList()
        ?.mapNotNull { addr -> if (addr is Inet4Address && !addr.isLoopbackAddress) addr.hostAddress else null }
        ?.firstOrNull { LanAddress.isLocalLanIpv4(it) }
        ?: continue
      if (preferred.any { name.startsWith(it) }) return ip
      if (secondary == null) secondary = ip
    }
    secondary
  }.getOrNull()
}
