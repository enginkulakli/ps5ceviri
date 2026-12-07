package expo.modules.ps5translator.core

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/** Pure-JVM IPv4 and IPv4-mapped IPv6 normalization helpers for LAN discovery and filtering. */
object LanAddress {
  fun normalizeIpv4(address: InetAddress?): String? {
    if (address == null) return null
    if (address is Inet4Address) return address.hostAddress
    if (address is Inet6Address) {
      val bytes = address.address
      if (bytes.size == 16 && isIpv4Mapped(bytes)) {
        return "${bytes[12].toInt() and 0xff}.${bytes[13].toInt() and 0xff}.${bytes[14].toInt() and 0xff}.${bytes[15].toInt() and 0xff}"
      }
    }
    return normalizeIpv4String(address.hostAddress)
  }

  fun normalizeIpv4String(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    var candidate = raw.trim()
    val zone = candidate.indexOf('%')
    if (zone >= 0) candidate = candidate.substring(0, zone)
    if (candidate.startsWith("[") && candidate.endsWith("]")) {
      candidate = candidate.substring(1, candidate.length - 1)
    }
    if (candidate.startsWith("::ffff:", ignoreCase = true)) {
      candidate = candidate.substring(7)
    }
    val octets = parseOctets(candidate) ?: return null
    return "${octets[0]}.${octets[1]}.${octets[2]}.${octets[3]}"
  }

  fun isLocalLanIpv4(raw: String?, allowLoopback: Boolean = false): Boolean {
    val octets = parseOctets(normalizeIpv4String(raw) ?: return false) ?: return false
    val a = octets[0]
    val b = octets[1]
    if (a == 0) return false
    if (allowLoopback && a == 127) return true
    if (a == 10) return true
    if (a == 172 && b in 16..31) return true
    if (a == 192 && b == 168) return true
    if (a == 169 && b == 254) return true
    return false
  }

  fun sameSubnet24(a: String?, b: String?): Boolean {
    val oa = parseOctets(normalizeIpv4String(a) ?: return false) ?: return false
    val ob = parseOctets(normalizeIpv4String(b) ?: return false) ?: return false
    return oa[0] == ob[0] && oa[1] == ob[1] && oa[2] == ob[2]
  }

  private fun isIpv4Mapped(bytes: ByteArray): Boolean {
    for (i in 0..9) if (bytes[i].toInt() != 0) return false
    return (bytes[10].toInt() and 0xff) == 0xff && (bytes[11].toInt() and 0xff) == 0xff
  }

  private fun parseOctets(ip: String): IntArray? {
    val parts = ip.split('.')
    if (parts.size != 4) return null
    val out = IntArray(4)
    for (i in 0..3) {
      val part = parts[i]
      if (part.isEmpty() || part.length > 3) return null
      if (part.length > 1 && part[0] == '0') return null
      var value = 0
      for (ch in part) {
        if (ch !in '0'..'9') return null
        value = value * 10 + (ch - '0')
      }
      if (value !in 0..255) return null
      out[i] = value
    }
    return out
  }
}
