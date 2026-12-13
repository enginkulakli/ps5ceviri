package expo.modules.ps5translator

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address

object NetworkUtils {
  data class Lan(val network: android.net.Network, val address: Inet4Address, val prefix: Int, val iface: String)

  @Suppress("DEPRECATION")
  fun lan(context: Context): Lan? {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    for (network in (listOfNotNull(cm.activeNetwork) + cm.allNetworks).distinct()) {
      val caps = cm.getNetworkCapabilities(network) ?: continue
      if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
      if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
      val properties = cm.getLinkProperties(network) ?: continue
      val links = properties.linkAddresses
      val link = links.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress } ?: continue
      return Lan(network, link.address as Inet4Address, link.prefixLength, properties.interfaceName ?: "—")
    }
    return null
  }

  fun localIpv4(context: Context) = lan(context)?.address?.hostAddress
  fun isOnWifi(context: Context) = lan(context) != null
}
