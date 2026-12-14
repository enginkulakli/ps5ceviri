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
  private var displayGeneration = 0L
  private var keepConnectedIp: String? = null
  private val scanner = java.util.concurrent.Executors.newSingleThreadExecutor()
  @Volatile internal var lastKnownTvIp: String? = null
    private set
  @Volatile internal var verifiedTvIp: String? = null
    private set
  @Volatile private var discoverySubtitlePort: Int = -1
  private val listeners = CopyOnWriteArraySet<(ServerSnapshot) -> Unit>()

  @Volatile internal var discovery: TvDiscovery? = null
    private set
  @Volatile internal var discoveryError: String? = null
    private set

  val core = SubtitleServerCore(
    onChange = { snap -> listeners.forEach { l -> runCatching { l(snap) } } },
    strictFilter = true,
    onClientRejected = { ip ->
      if (LanAddress.isLocalLanIpv4(ip)) showIncomingCandidate(ip)
    },
    authenticatedPeer = { ip -> access.admit(ip, android.os.SystemClock.elapsedRealtime()) },
  )

  private fun showIncomingCandidate(ip: String) {
    core.showCandidate(ip)
  }

  private fun scanForDisplay(context: Context, epoch: Long) {
    val prefs = ServerPrefs(context)
    val generation = synchronized(peerLock) { displayGeneration }
    val known = prefs.knownTvIdentity
    val previous = prefs.allowedIp
    scanner.execute {
      val found = runCatching { TvLanScanner.scan(context, 1500, listOfNotNull(previous)) }.getOrNull() ?: return@execute
      val address = expo.modules.ps5translator.core.TvLanDiscovery.resolveMovedTvIp(found, known, previous)
        ?: found.singleOrNull()?.ip ?: return@execute
      synchronized(peerLock) {
        if (generation == displayGeneration && epoch == access.epoch() && core.snapshot().candidateIp == null) core.showCandidate(address)
      }
    }
  }

  internal fun attachContext(context: Context) {
    synchronized(peerLock) {
      if (appContext != null) return
      appContext = context.applicationContext
      applyFilter(ServerPrefs(context))
    }
  }

  private fun applyFilter(prefs: ServerPrefs, invalidateClients: Boolean = false) {
    access.configure(prefs.selectedTv, prefs.manualTv, prefs.allowedIp)
    verifiedTvIp = access.selectedVerifiedAddress()
    lastKnownTvIp = verifiedTvIp ?: discovery?.lastKnownAddress(prefs.selectedTv) ?: prefs.allowedIp
    if (verifiedTvIp != null || prefs.manualTv || invalidateClients) keepConnectedIp = null
    core.setAllowedIp(access.effectiveAddress(), invalidateClients, keepConnectedIp)
  }

  fun configure(context: Context, manual: Boolean, ip: String?) = synchronized(peerLock) {
    val prefs = ServerPrefs(context)
    val changed = prefs.manualTv != manual
    // Keep only the socket previously admitted by the explicit manual rule.
    // A new socket, even at the same address, must pass the automatic HMAC gate.
    if (changed && !manual) keepConnectedIp = prefs.allowedIp
    prefs.manualTv = manual
    if (manual) prefs.allowedIp = ip?.let { LanAddress.normalizeIpv4String(it) }
    applyFilter(prefs)
  }

  fun selectTv(context: Context, id: String) = synchronized(peerLock) {
    require(discovery?.pairedIds()?.contains(id) == true)
    val prefs = ServerPrefs(context)
    val changed = prefs.selectedTv != id
    prefs.selectedTv = id
    applyFilter(prefs, changed && !prefs.manualTv)
  }

  @Synchronized
  fun forgetTv(context: Context, id: String): String? {
    val current = checkNotNull(discovery) { "TV sunucusu çalışmıyor." }
    var removedAddress: String? = null
    current.forget(id) { saved ->
      synchronized(peerLock) {
        displayGeneration++
        val prefs = ServerPrefs(context)
        val selected = prefs.selectedTv == id
        val address = access.forget(id, saved)
        removedAddress = address
        if (selected) {
          prefs.selectedTv = null
          prefs.knownTvIdentity = null
        }
        if (address != null) {
          if (keepConnectedIp == address) keepConnectedIp = null
          if (prefs.allowedIp == address) {
            prefs.allowedIp = null
            prefs.manualTv = false
          }
          if (core.snapshot().candidateIp == address) core.showCandidate(null)
        }
        applyFilter(prefs)
      }
    }
    return removedAddress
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
        synchronized(peerLock) {
          discovery = candidate
          applyFilter(ServerPrefs(context))
        }
        discoverySubtitlePort = port
        discoveryError = null
        scanForDisplay(context.applicationContext, epoch)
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
      keepConnectedIp = null
      core.showCandidate(null)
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
