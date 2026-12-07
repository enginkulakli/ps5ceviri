package expo.modules.ps5translator

import android.content.Context
import expo.modules.ps5translator.core.LanAddress
import expo.modules.ps5translator.core.ServerSnapshot
import expo.modules.ps5translator.core.SubtitleServerCore
import expo.modules.ps5translator.core.TvDiscoveryCore
import expo.modules.ps5translator.core.TvLanDiscovery
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-wide owner of the WebSocket server and LAN TV discovery. The foreground service controls
 * its lifecycle; the Expo module reads state and sends subtitles. Listeners are weakly coupled.
 */
object ServerController {
  @Volatile var localIp: String? = null
  @Volatile var wifiConnected: Boolean = false
  @Volatile private var appContext: Context? = null
  @Volatile private var recognizedTvIp: String? = null
  @Volatile private var discoverySubtitlePort: Int = -1

  private val listeners = CopyOnWriteArraySet<(ServerSnapshot) -> Unit>()
  private val lastRejectedScanAtMs = AtomicLong(0L)
  private val lanProbeExecutor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "tv-lan-probe").apply { isDaemon = true }
  }

  @Volatile internal var discovery: TvDiscovery? = null
    private set
  @Volatile internal var discoveryError: String? = null
    private set

  val core = SubtitleServerCore(
    onChange = { snap -> listeners.forEach { l -> runCatching { l(snap) } } },
    authenticatedPeer = { ip -> isAuthorizedPeer(ip) },
    onClientConnected = { ip -> onTvConnected(ip) },
    onClientRejected = { ip -> onTvRejected(ip) },
  )

  internal fun attachContext(context: Context) {
    appContext = context.applicationContext
  }

  private fun isAuthorizedPeer(ip: String): Boolean {
    val normalized = LanAddress.normalizeIpv4String(ip) ?: return false
    if (discovery?.permits(normalized) == true) return true
    return recognizedTvIp != null && recognizedTvIp == normalized
  }

  @Synchronized
  internal fun startDiscovery(context: Context, port: Int): Boolean {
    attachContext(context)
    stopDiscovery()
    if (port == TvDiscoveryCore.DEFAULT_PORT) {
      discoveryError = "Otomatik TV keşfi için 8790 dışındaki bir altyazı portunu seçin. Manuel bağlantı kullanılabilir."
      notifyChanged()
      return false
    }
    var lastError: String? = null
    for (attempt in 1..3) {
      val candidate = TvDiscovery(
        context = context.applicationContext,
        subtitlePort = port,
        localIpProvider = { localIp ?: NetworkUtils.localIpv4(context.applicationContext) },
        onPeerVerified = { _, address ->
          recognizedTvIp = address
          core.clearError()
          notifyChanged()
        },
      )
      val err = runCatching { candidate.start(2500) }.getOrElse {
        it.message ?: "Otomatik TV keşfi açılamadı. Manuel bağlantı kullanılabilir."
      }
      if (err == null) {
        discovery = candidate
        discoverySubtitlePort = port
        discoveryError = null
        notifyChanged()
        return true
      }
      candidate.shutdown()
      lastError = err
      if (attempt < 3) runCatching { Thread.sleep(250L * attempt) }
    }
    discoveryError = lastError ?: "Otomatik TV keşfi açılamadı. Manuel bağlantı kullanılabilir."
    notifyChanged()
    return false
  }

  @Synchronized
  internal fun ensureDiscoveryHealthy(context: Context, port: Int): Boolean {
    attachContext(context)
    if (port == TvDiscoveryCore.DEFAULT_PORT) {
      stopDiscovery()
      discoveryError = "Otomatik TV keşfi için 8790 dışındaki bir altyazı portunu seçin. Manuel bağlantı kullanılabilir."
      notifyChanged()
      return false
    }
    val current = discovery
    if (current != null && current.isHealthy() && discoverySubtitlePort == port) {
      return true
    }
    return startDiscovery(context, port)
  }

  @Synchronized
  internal fun stopDiscovery() {
    val previous = discovery
    discovery = null
    discoverySubtitlePort = -1
    discoveryError = null
    previous?.shutdown()
  }

  internal fun resetManualTvOverride(context: Context) {
    attachContext(context)
    recognizedTvIp = null
    ServerPrefs(context.applicationContext).knownTvIdentity = null
  }

  internal fun refreshKnownTvIpAsync(context: Context) {
    attachContext(context)
    val ctx = context.applicationContext
    val prefs = ServerPrefs(ctx)
    val knownId = prefs.knownTvIdentity ?: return
    val configuredIp = prefs.allowedIp ?: return
    lanProbeExecutor.execute {
      runCatching {
        val sightings = TvLanScanner.scan(
          ctx,
          timeoutMs = 1500,
          candidateIps = listOfNotNull(configuredIp, recognizedTvIp),
        )
        val resolved = TvLanDiscovery.resolveMovedTvIp(sightings, knownId, configuredIp)
        if (resolved != null) {
          recognizedTvIp = resolved
          if (resolved != configuredIp) core.clearError()
          notifyChanged()
        }
      }
    }
  }

  private fun onTvConnected(ip: String) {
    val ctx = appContext ?: return
    val normalized = LanAddress.normalizeIpv4String(ip) ?: return
    if (!LanAddress.isLocalLanIpv4(normalized)) return
    lanProbeExecutor.execute {
      runCatching {
        val sighting = TvLanScanner.inspectHost(normalized, timeoutMs = 800) ?: return@execute
        val identity = sighting.identity ?: return@execute
        ServerPrefs(ctx).knownTvIdentity = identity
        recognizedTvIp = normalized
      }
    }
  }

  private fun onTvRejected(ip: String) {
    val ctx = appContext ?: return
    val normalized = LanAddress.normalizeIpv4String(ip) ?: return
    if (!LanAddress.isLocalLanIpv4(normalized)) return
    val knownId = ServerPrefs(ctx).knownTvIdentity ?: return
    val now = System.currentTimeMillis()
    val prev = lastRejectedScanAtMs.get()
    if (now - prev < 3000L || !lastRejectedScanAtMs.compareAndSet(prev, now)) return
    lanProbeExecutor.execute {
      runCatching {
        val direct = TvLanScanner.inspectHost(normalized, timeoutMs = 800)
        val sightings = if (direct?.identity != null) {
          listOf(direct)
        } else {
          TvLanScanner.scan(ctx, timeoutMs = 1500, candidateIps = listOf(normalized))
        }
        val resolved = TvLanDiscovery.resolveMovedTvIp(sightings, knownId, ServerPrefs(ctx).allowedIp)
        if (resolved == normalized) {
          recognizedTvIp = normalized
          core.clearError()
          notifyChanged()
        }
      }
    }
  }

  fun addListener(l: (ServerSnapshot) -> Unit) { listeners.add(l) }
  fun removeListener(l: (ServerSnapshot) -> Unit) { listeners.remove(l) }

  fun notifyChanged() {
    val snap = core.snapshot()
    listeners.forEach { l -> runCatching { l(snap) } }
  }
}
