package expo.modules.ps5translator

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import expo.modules.ps5translator.core.DeviceDiscoveryProof
import expo.modules.ps5translator.core.LanAddress
import expo.modules.ps5translator.core.TvDiscoveryCore
import expo.modules.ps5translator.core.TvPairingStore
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android wrapper around pure-JVM [TvDiscoveryCore] backed by Android Keystore AES-GCM storage.
 * Preserves the exact `ps5_tv_discovery` preferences and `ps5_tv_discovery_v1` key alias from 4.0.1.
 */
internal class TvDiscovery(
  context: Context,
  subtitlePort: Int,
  localIpProvider: () -> String? = { ServerController.localIp },
  onPeerVerified: (id: String, address: String) -> Unit = { _, _ -> },
) {
  private val store = AndroidTvDiscoveryStore(context.applicationContext)
  fun forget(id: String, onRemoved: (String?) -> Unit) = core.forget(id, onRemoved)
  fun pairedIds() = store.pairedIds()
  fun lastKnownAddress(selected: String?): String? =
    (selected ?: pairedIds().singleOrNull())?.let(store::readVerifiedAddress)

  private val core = TvDiscoveryCore(
    store = store,
    subtitlePort = subtitlePort,
    discoveryPort = TvDiscoveryCore.DEFAULT_PORT,
    allowLoopback = false,
    clock = { SystemClock.elapsedRealtime() },
    localIpProvider = localIpProvider,
    onPeerVerified = onPeerVerified,
  )

  fun start(timeoutMs: Long = 3000): String? = core.start(timeoutMs)

  fun isHealthy(): Boolean = core.isHealthy()

  fun approve(id: String, code: String) = core.approve(id, code)

  fun permits(address: String): Boolean = core.permits(address)

  fun snapshot(): Bundle {
    val snap = core.snapshot()
    return Bundle().apply {
      putBoolean("available", snap.available)
      putString("error", snap.error)
      val waiting = snap.waiting.map { peer ->
        Bundle().apply { putString("id", peer.id); putString("ip", peer.ip); putBoolean("numeric", peer.numeric) }
      }
      putParcelableArrayList("waiting", ArrayList(waiting))
      val paired = snap.paired.map { peer ->
        Bundle().apply { putString("id", peer.id); putString("ip", peer.ip) }
      }
      putParcelableArrayList("paired", ArrayList(paired))
    }
  }

  fun shutdown() = core.shutdown()
}

private class AndroidTvDiscoveryStore(context: Context) : TvPairingStore {
  private val prefs = context.getSharedPreferences("ps5_tv_discovery", Context.MODE_PRIVATE)

  override val identity: String = prefs.getString("identity", null) ?: DeviceDiscoveryProof.randomId().also {
    check(prefs.edit().putString("identity", it).commit())
  }

  override fun pairedIds(): List<String> = prefs.all.keys.filter(DeviceDiscoveryProof::validId)

  override fun readKey(id: String): ByteArray? = runCatching {
    val encoded = prefs.getString(id, null) ?: return null
    val payload = Base64.decode(encoded, Base64.NO_WRAP)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, encryptionKey(), GCMParameterSpec(128, payload.copyOfRange(0, 12)))
    cipher.updateAAD(id.toByteArray(Charsets.UTF_8))
    cipher.doFinal(payload, 12, payload.size - 12)
  }.getOrNull()

  @Synchronized
  override fun saveKey(id: String, key: ByteArray) {
    check(id in pairedIds() || pairedIds().size < 16)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, encryptionKey())
    cipher.updateAAD(id.toByteArray(Charsets.UTF_8))
    val encrypted = Base64.encodeToString(cipher.iv + cipher.doFinal(key), Base64.NO_WRAP)
    check(prefs.edit().putString(id, encrypted).commit())
  }

  @Synchronized
  override fun removePeer(id: String) {
    require(DeviceDiscoveryProof.validId(id))
    check(prefs.edit().remove(id).remove("ip_$id").commit())
  }

  override fun readVerifiedAddress(id: String): String? =
    LanAddress.normalizeIpv4String(prefs.getString("ip_$id", null))

  @Synchronized
  override fun saveVerifiedAddress(id: String, address: String) {
    val normalized = LanAddress.normalizeIpv4String(address) ?: return
    prefs.edit().putString("ip_$id", normalized).apply()
  }

  @Synchronized
  private fun encryptionKey(): SecretKey {
    val alias = "ps5_tv_discovery_v1"
    val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    return keys.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance(
      KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore",
    ).apply {
      init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
    }.generateKey()
  }
}
