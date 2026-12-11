package expo.modules.ps5translator

import android.content.Context
import expo.modules.ps5translator.core.LanAddress
import expo.modules.ps5translator.core.ServerSnapshot
import expo.modules.ps5translator.core.SubtitleServerCore
import expo.modules.ps5translator.core.TvDiscoveryCore
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Process-wide owner of the WebSocket server and LAN TV discovery. The foreground service controls
 * its lifecycle; the Expo module reads state and sends subtitles. Listeners are weakly coupled.
 */
object ServerController {
  @Volatile var localIp: String? = null
  @Volatile var wifiConnected: Boolean = false
  @Volatile private var appContext: Context? = null
  private val peerLock = Any()
  private val access = TvPeerAccess()
  @Volatile private var discoverySubtitlePort: Int = -1
  private val listeners = CopyOnWriteArraySet<(ServerSnapshot) -> Unit>()

  @Volatile internal var discovery: TvDiscovery? = null
    private set
  @Volatile internal var discoveryError: String? = null
    private set

  val core = SubtitleServerCore(
    onChange = { snap -> listeners.forEach { l -> runCatching { l(snap) } } },
    strictFilter = true,
    authenticatedPeer = { ip -> access.admit(ip, android.os.SystemClock.elapsedRealtime()) },
  )

  internal fun attachContext(context: Context) {
    synchronized(peerLock) {
      if (appContext != null) return
      appContext = context.applicationContext
      applyFilter(ServerPrefs(context))
    }
  }

  private fun applyFilter(prefs: ServerPrefs, invalidateClients: Boolean = false) {
    access.configure(prefs.selectedTv, prefs.manualTv, prefs.allowedIp)
    core.setAllowedIp(access.effectiveAddress(), invalidateClients)
  }

  fun configure(context: Context, manual: Boolean, ip: String?) = synchronized(peerLock) {
    val prefs = ServerPrefs(context)
    val changed = prefs.manualTv != manual
    prefs.manualTv = manual
    if (manual) prefs.allowedIp = ip?.let { LanAddress.normalizeIpv4String(it) }
    applyFilter(prefs, changed)
  }

  fun selectTv(context: Context, id: String) = synchronized(peerLock) {
    require(discovery?.pairedIds()?.contains(id) == true)
    val prefs = ServerPrefs(context)
    val changed = prefs.selectedTv != id
    prefs.selectedTv = id
    applyFilter(prefs, changed && !prefs.manualTv)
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
      val epoch = access.epoch()
      lateinit var candidate: TvDiscovery
      candidate = TvDiscovery(
        context = context.applicationContext,
        subtitlePort = port,
        localIpProvider = { localIp ?: NetworkUtils.localIpv4(context.applicationContext) },
        onPeerVerified = { id, address ->
          synchronized(peerLock) {
            if (access.verified(epoch, id, address, android.os.SystemClock.elapsedRealtime())) {
              val prefs = ServerPrefs(context)
              if (prefs.selectedTv == null && candidate.pairedIds().singleOrNull() == id) prefs.selectedTv = id
              applyFilter(prefs)
              android.util.Log.i("TvDiscovery", "HMAC verified; selected=${prefs.selectedTv == id}")
            }
          }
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
    synchronized(peerLock) {
      access.resetLan()
      appContext?.let { applyFilter(ServerPrefs(it)) }
    }
    previous?.shutdown()
  }

  fun addListener(l: (ServerSnapshot) -> Unit) { listeners.add(l) }
  fun removeListener(l: (ServerSnapshot) -> Unit) { listeners.remove(l) }

  fun notifyChanged() {
    val snap = core.snapshot()
    listeners.forEach { l -> runCatching { l(snap) } }
  }
}
