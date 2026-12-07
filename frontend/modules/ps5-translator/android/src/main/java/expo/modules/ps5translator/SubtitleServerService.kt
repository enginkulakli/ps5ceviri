package expo.modules.ps5translator

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import expo.modules.ps5translator.core.ServerSnapshot

/**
 * Foreground service (type connectedDevice) that keeps the TV WebSocket server and LAN discovery
 * alive while the app is in the background or the screen is off, and self-heals on Wi-Fi/DHCP IP
 * changes or device restarts.
 */
class SubtitleServerService : Service() {
  companion object {
    const val ACTION_START = "expo.modules.ps5translator.START"
    const val ACTION_STOP = "expo.modules.ps5translator.STOP"
    const val ACTION_CHECK_HEALTH = "expo.modules.ps5translator.CHECK_HEALTH"
    private const val CHANNEL_ID = "tv_subtitle_server"
    private const val NOTIF_ID = 8787
    private const val NETWORK_DEBOUNCE_MS = 350L
    private const val RETRY_DELAY_MS = 3000L

    fun start(context: Context) {
      val i = Intent(context, SubtitleServerService::class.java).setAction(ACTION_START)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i) else context.startService(i)
    }

    fun stop(context: Context) {
      val i = Intent(context, SubtitleServerService::class.java).setAction(ACTION_STOP)
      runCatching { context.startService(i) }
    }

    fun checkHealth(context: Context) {
      if (!ServerController.core.isRunning() && !ServerPrefs(context).shouldRun) return
      val i = Intent(context, SubtitleServerService::class.java).setAction(ACTION_CHECK_HEALTH)
      runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ServerController.core.isRunning()) {
          context.startForegroundService(i)
        } else {
          context.startService(i)
        }
      }
    }
  }

  private lateinit var worker: HandlerThread
  private lateinit var handler: Handler
  private var wifiLock: WifiManager.WifiLock? = null
  private var wakeLock: PowerManager.WakeLock? = null
  private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null
  private var lanNetworkCallback: ConnectivityManager.NetworkCallback? = null
  private val snapshotListener: (ServerSnapshot) -> Unit = { snap -> updateNotification(snap) }
  private var lastNotifKey = ""
  @Volatile private var pendingLostMessage: String? = null
  private var discoveryRetryCount = 0

  private val networkRefreshRunnable = Runnable { performNetworkRefresh() }
  private val recoveryRetryRunnable = Runnable { performRecoveryRetry() }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    ServerController.attachContext(this)
    worker = HandlerThread("tv-ws-service").also { it.start() }
    handler = Handler(worker.looper)
    createChannel()
    ServerController.addListener(snapshotListener)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    // Must call startForeground quickly after startForegroundService, also for STOP.
    goForeground(buildNotification(ServerController.core.snapshot()))
    val prefs = ServerPrefs(this)
    when (intent?.action) {
      ACTION_STOP -> {
        prefs.shouldRun = false
        handler.removeCallbacks(networkRefreshRunnable)
        handler.removeCallbacks(recoveryRetryRunnable)
        handler.post {
          ServerController.stopDiscovery()
          ServerController.core.stop()
          stopSelfSafely()
        }
        return START_NOT_STICKY
      }
      ACTION_CHECK_HEALTH -> {
        if (!prefs.shouldRun && !ServerController.core.isRunning()) {
          stopSelfSafely()
          return START_NOT_STICKY
        }
        acquireLocks()
        registerNetworkCallbacks()
        scheduleNetworkRefresh(null)
        return START_STICKY
      }
      else -> {
        // ACTION_START, or null intent when the system restarts a sticky service
        val isAutomaticRestart = intent == null
        if (isAutomaticRestart && !prefs.shouldRun) {
          stopSelfSafely()
          return START_NOT_STICKY
        }
        prefs.shouldRun = true
        acquireLocks()
        registerNetworkCallbacks()
        handler.post {
          ensureRunningOnWorker(prefs, isAutomaticRestart)
        }
      }
    }
    return START_STICKY
  }

  private fun ensureRunningOnWorker(prefs: ServerPrefs, isAutomaticRestart: Boolean) {
    val newIp = NetworkUtils.localIpv4(this)
    val wifi = NetworkUtils.isOnWifi(this)
    ServerController.localIp = newIp
    ServerController.wifiConnected = wifi
    if (!wifi) {
      ServerController.core.recordError("Wi-Fi bağlı değil. TV aynı Wi-Fi ağında olmalı.")
    }
    val snap = ServerController.core.snapshot()
    if (snap.running && snap.port == prefs.port) {
      ServerController.core.setAllowedIp(prefs.allowedIp)
      if (!ServerController.ensureDiscoveryHealthy(this, prefs.port)) {
        scheduleRecoveryRetry()
      } else {
        discoveryRetryCount = 0
      }
      if (wifi && prefs.allowedIp != null && snap.clients.isEmpty()) {
        ServerController.refreshKnownTvIpAsync(this)
      }
      ServerController.notifyChanged()
      return
    }
    val err = ServerController.core.start(prefs.port, prefs.allowedIp)
    if (err == null) {
      val discoveryOk = ServerController.startDiscovery(this, prefs.port)
      if (!discoveryOk) scheduleRecoveryRetry() else discoveryRetryCount = 0
      if (wifi && prefs.allowedIp != null) ServerController.refreshKnownTvIpAsync(this)
    } else {
      ServerController.stopDiscovery()
      if (!isAutomaticRestart) {
        prefs.shouldRun = false
      } else {
        scheduleRecoveryRetry()
      }
    }
    ServerController.notifyChanged()
  }

  private fun stopSelfSafely() {
    handler.removeCallbacks(networkRefreshRunnable)
    handler.removeCallbacks(recoveryRetryRunnable)
    releaseLocks()
    unregisterNetworkCallbacks()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
    stopSelf()
  }

  override fun onDestroy() {
    handler.removeCallbacks(networkRefreshRunnable)
    handler.removeCallbacks(recoveryRetryRunnable)
    ServerController.removeListener(snapshotListener)
    ServerController.stopDiscovery()
    ServerController.core.stop()
    releaseLocks()
    unregisterNetworkCallbacks()
    worker.quitSafely()
    super.onDestroy()
  }

  private fun goForeground(n: Notification) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    } else {
      startForeground(NOTIF_ID, n)
    }
  }

  // ---------- locks ----------
  private fun acquireLocks() {
    if (wifiLock == null) {
      val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
      val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
      wifiLock = wm.createWifiLock(mode, "ps5translator:tv").apply { setReferenceCounted(false); acquire() }
    }
    if (wakeLock == null) {
      val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
      wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ps5translator:tv").apply { setReferenceCounted(false); acquire() }
    }
  }

  private fun releaseLocks() {
    wifiLock?.let { if (it.isHeld) it.release() }
    wifiLock = null
    wakeLock?.let { if (it.isHeld) it.release() }
    wakeLock = null
  }

  // ---------- network changes ----------
  private fun registerNetworkCallbacks() {
    val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    if (defaultNetworkCallback == null) {
      val cb = createNetworkCallback()
      try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) cm.registerDefaultNetworkCallback(cb, handler)
        else cm.registerDefaultNetworkCallback(cb)
        defaultNetworkCallback = cb
      } catch (_: Throwable) {}
    }
    if (lanNetworkCallback == null) {
      val lanRequest = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .build()
      val cb = createNetworkCallback()
      try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) cm.registerNetworkCallback(lanRequest, cb, handler)
        else cm.registerNetworkCallback(lanRequest, cb)
        lanNetworkCallback = cb
      } catch (_: Throwable) {}
    }
  }

  private fun createNetworkCallback() = object : ConnectivityManager.NetworkCallback() {
    override fun onAvailable(network: Network) = scheduleNetworkRefresh(null)
    override fun onLost(network: Network) = scheduleNetworkRefresh("Wi-Fi bağlantısı koptu. Yeniden bağlanınca TV otomatik bağlanabilir.")
    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = scheduleNetworkRefresh(null)
    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = scheduleNetworkRefresh(null)
  }

  private fun scheduleNetworkRefresh(lostMessage: String?) {
    if (lostMessage != null) pendingLostMessage = lostMessage
    handler.removeCallbacks(networkRefreshRunnable)
    handler.postDelayed(networkRefreshRunnable, NETWORK_DEBOUNCE_MS)
  }

  private fun performNetworkRefresh() {
    val lostMessage = pendingLostMessage
    pendingLostMessage = null
    val prefs = ServerPrefs(this)
    val oldIp = ServerController.localIp
    val newIp = NetworkUtils.localIpv4(this)
    val wifi = NetworkUtils.isOnWifi(this)
    ServerController.localIp = newIp
    ServerController.wifiConnected = wifi

    if (!wifi) {
      ServerController.core.disconnectClientsNotOn(null)
      if (lostMessage != null) ServerController.core.recordError(lostMessage)
      ServerController.notifyChanged()
      return
    }

    val ipChanged = oldIp != null && newIp != null && oldIp != newIp
    if (ipChanged) {
      ServerController.core.disconnectClientsNotOn(newIp)
      ServerController.core.recordError(
        "Tablet IP adresi değişti: $oldIp → $newIp. Eşleştirilmiş TV adresi yeniden bulur. Manuel bağlantıda TV’de yeni adresi kullanın.",
      )
    }

    if (prefs.shouldRun) {
      if (!ServerController.core.isRunning()) {
        val err = ServerController.core.start(prefs.port, prefs.allowedIp)
        if (err == null) {
          if (!ServerController.startDiscovery(this, prefs.port)) scheduleRecoveryRetry()
          else discoveryRetryCount = 0
        } else {
          scheduleRecoveryRetry()
        }
      } else {
        if (!ServerController.ensureDiscoveryHealthy(this, prefs.port)) {
          scheduleRecoveryRetry()
        } else {
          discoveryRetryCount = 0
        }
      }
      if (prefs.allowedIp != null && (ipChanged || ServerController.core.clientCount() == 0)) {
        ServerController.refreshKnownTvIpAsync(this)
      }
    }
    ServerController.notifyChanged()
  }

  private fun scheduleRecoveryRetry() {
    if (discoveryRetryCount >= 5) return
    discoveryRetryCount++
    handler.removeCallbacks(recoveryRetryRunnable)
    handler.postDelayed(recoveryRetryRunnable, RETRY_DELAY_MS * discoveryRetryCount)
  }

  private fun performRecoveryRetry() {
    val prefs = ServerPrefs(this)
    if (!prefs.shouldRun) return
    if (!ServerController.core.isRunning()) {
      val err = ServerController.core.start(prefs.port, prefs.allowedIp)
      if (err != null) {
        scheduleRecoveryRetry()
        ServerController.notifyChanged()
        return
      }
    }
    if (!ServerController.ensureDiscoveryHealthy(this, prefs.port)) {
      scheduleRecoveryRetry()
    } else {
      discoveryRetryCount = 0
    }
    ServerController.notifyChanged()
  }

  private fun unregisterNetworkCallbacks() {
    val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    defaultNetworkCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
    defaultNetworkCallback = null
    lanNetworkCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
    lanNetworkCallback = null
  }

  // ---------- notification ----------
  private fun createChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val nm = getSystemService(NotificationManager::class.java)
      val ch = NotificationChannel(CHANNEL_ID, "TV altyazı sunucusu", NotificationManager.IMPORTANCE_LOW)
      ch.description = "TV'ye altyazı gönderen sunucu çalışırken gösterilir"
      ch.setShowBadge(false)
      nm.createNotificationChannel(ch)
    }
  }

  private fun buildNotification(snap: ServerSnapshot): Notification {
    val ip = ServerController.localIp ?: "IP yok"
    val title = if (snap.running) "TV sunucusu çalışıyor" else "TV sunucusu başlatılıyor"
    val text = if (snap.running) "ws://$ip:${snap.port} · ${snap.clients.size} TV bağlı" else "ws://$ip:${snap.port}"
    val launch = packageManager.getLaunchIntentForPackage(packageName)
    val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
    val contentPi = launch?.let { PendingIntent.getActivity(this, 0, it, piFlags) }
    val stopPi = PendingIntent.getService(this, 1, Intent(this, SubtitleServerService::class.java).setAction(ACTION_STOP), piFlags)
    val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID) else @Suppress("DEPRECATION") Notification.Builder(this)
    b.setContentTitle(title)
      .setContentText(text)
      .setSmallIcon(android.R.drawable.stat_sys_upload)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .addAction(Notification.Action.Builder(null, "Durdur", stopPi).build())
    contentPi?.let { b.setContentIntent(it) }
    return b.build()
  }

  private fun updateNotification(snap: ServerSnapshot) {
    val key = "${snap.running}|${snap.clients.size}|${ServerController.localIp}|${snap.port}"
    if (key == lastNotifKey) return
    lastNotifKey = key
    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    try { nm.notify(NOTIF_ID, buildNotification(snap)) } catch (_: Throwable) {}
  }
}
