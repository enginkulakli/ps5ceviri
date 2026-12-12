package expo.modules.ps5translator.core

import org.whispersystems.curve25519.Curve25519
import java.security.MessageDigest

/** The TV commits to its ephemeral key before receiving our fresh public key. */
internal class TvPairingSession(private val commitment: String) {
  private val curve = Curve25519.getInstance(Curve25519.JAVA)
  private val ephemeral = curve.generateKeyPair()
  val publicKey = ephemeral.publicKey.hex()
  private var code: String? = null
  private var credential: ByteArray? = null
  val ready get() = code != null

  fun reveal(tvId: String, nonce: String, tvPublic: String, salt: String, sequence: String) {
    require(!ready && Regex("[0-9a-f]{64}").matches(tvPublic) && DeviceDiscoveryProof.validId(salt))
    val binding = "ps5-tv-pair-v2|$tvId|$nonce|$tvPublic|$salt"
    require(digest(binding).contentEquals(commitment.decode()))
    val shared = curve.calculateAgreement(tvPublic.decode(), ephemeral.privateKey)
    require(shared.any { it.toInt() != 0 })
    val context = "$sequence|$commitment|$publicKey|$tvPublic|$salt"
    credential = DeviceDiscoveryProof.sign(shared, "pair-key", context).take(32).decode()
    val digits = DeviceDiscoveryProof.sign(shared, "pair-code", context).take(12).toLong(16) % 1_000_000
    code = digits.toString().padStart(6, '0')
    shared.fill(0)
    ephemeral.privateKey.fill(0)
  }

  fun approve(input: String): ByteArray {
    require(ready && input == code) { "Kod eşleşmedi. TV’de yeniden eşleştirme başlatın." }
    code = null
    return requireNotNull(credential).also { credential = null }
  }

  private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
  private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }
  private fun String.decode() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
