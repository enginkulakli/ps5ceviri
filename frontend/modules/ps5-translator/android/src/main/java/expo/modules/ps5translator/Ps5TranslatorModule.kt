package expo.modules.ps5translator

import android.annotation.SuppressLint
import android.view.Window
import android.view.WindowManager
import expo.modules.ps5translator.core.ScreenOnPolicy
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import expo.modules.kotlin.Promise
import expo.modules.kotlin.exception.CodedException
import expo.modules.kotlin.exception.Exceptions
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import expo.modules.kotlin.records.Field
import expo.modules.kotlin.records.Record
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.concurrent.TimeUnit
import expo.modules.ps5translator.core.SendStatus
import expo.modules.ps5translator.core.ServerSnapshot

private const val STATE_EVENT = "onServerState"

class ServerStartException(message: String) : CodedException("ERR_TV_SERVER_START", message, null)

class RemotePlayArguments : Record {
  @Field var settingsJson: String = "{}"
  @Field var keepWifiAwake: Boolean = true
  @Field var manualAddress: Boolean = false
  @Field var pairingReference: String? = null
}

class Ps5TranslatorModule : Module() {
  private val context: Context
    get() = appContext.reactContext ?: throw Exceptions.ReactContextLost()
  private val mainHandler = Handler(Looper.getMainLooper())

  private var keepScreenOn = false
  private var foreground = false
  private var ownedWindow: Window? = null
  private val screenCheck = Runnable { refreshScreenFlag() }

  private fun refreshScreenFlag() {
    mainHandler.removeCallbacks(screenCheck)
    val remote = RemotePlayService.status
    val active = ScreenOnPolicy.active(
      keepScreenOn, foreground, remote.active && remote.streaming, remote.error != null,
      BackgroundTranslator.enabled && BackgroundTranslator.status == "running",
      ScreenCaptureFrames.latest != null && ScreenCaptureFrames.lastError == null,
    )
    val window = if (active) appContext.currentActivity?.window else null
    val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
    if (ownedWindow !== window) {
      ownedWindow?.clearFlags(flag)
      ownedWindow = null
      if (window != null && (window.attributes.flags and flag) == 0) {
        window.addFlags(flag)
        ownedWindow = window
      }
    }
    if (keepScreenOn && foreground) mainHandler.postDelayed(screenCheck, 500L)
  }

  private val listener: (ServerSnapshot) -> Unit = { snap ->
    // sendEvent must run on the main thread
    mainHandler.post { runCatching { sendEvent(STATE_EVENT, toBundle(snap)) } }
  }

  override fun definition() = ModuleDefinition {
    Name("Ps5Translator")

    Events(STATE_EVENT)

    OnCreate { ServerController.addListener(listener) }
    OnActivityEntersForeground {
      mainHandler.post { foreground = true; refreshScreenFlag() }
    }
    OnActivityEntersBackground {
      mainHandler.post { foreground = false; refreshScreenFlag() }
    }
    AsyncFunction("setKeepScreenOn") { enabled: Boolean ->
      mainHandler.post {
        keepScreenOn = enabled
        foreground = appContext.currentActivity?.hasWindowFocus() == true || foreground
        refreshScreenFlag()
      }
      Unit
    }
    OnDestroy {
      ServerController.removeListener(listener)
      mainHandler.removeCallbacksAndMessages(null)
      mainHandler.post {
        foreground = false
        keepScreenOn = false
        refreshScreenFlag()
      }
    }

    AsyncFunction("getServerState") {
      ServerController.attachContext(context)
      val snap = ServerController.core.snapshot()
      if (snap.running && ServerController.discovery?.isHealthy() != true && snap.port != 8790) {
        SubtitleServerService.checkHealth(context)
      }
      toBundle(snap)
    }

    AsyncFunction("getTvDiscovery") {
      ServerController.discovery?.snapshot() ?: Bundle().apply {
        putBoolean("available", false)
        putString("error", ServerController.discoveryError)
        putParcelableArrayList("waiting", arrayListOf<Bundle>())
        putParcelableArrayList("paired", arrayListOf<Bundle>())
      }
    }

    AsyncFunction("approveDiscoveredTv") { id: String, code: String ->
      val discovery = ServerController.discovery ?: throw IllegalStateException("Önce TV sunucusunu başlatın.")
      discovery.approve(id, code)
    }

    AsyncFunction("hasOverlayPermission") {
      Settings.canDrawOverlays(context)
    }

    AsyncFunction("requestOverlayPermission") {
      context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
        .setData(Uri.parse("package:${context.packageName}"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    AsyncFunction("showTranslationOverlay") { text: String ->
      mainHandler.post { TranslationOverlay.show(context, text) }
    }

    AsyncFunction("startScreenCapture") {
      val intent = Intent(context, CapturePermissionActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      context.startActivity(intent)
    }

    AsyncFunction("stopScreenCapture") {
      context.stopService(Intent(context, ScreenCaptureService::class.java))
    }

    AsyncFunction("startBackgroundTranslation") { json: String ->
      BackgroundTranslator.start(context.applicationContext, TranslationOptions.parse(json))
    }

    AsyncFunction("stopBackgroundTranslation") {
      BackgroundTranslator.stop(context.applicationContext)
    }

    AsyncFunction("setTranslationSystem") { system: String ->
      BackgroundTranslator.setSmartMode(system == "smart")
    }

    AsyncFunction("getBackgroundTranslationStatus") {
      Bundle().apply {
        putBoolean("enabled", BackgroundTranslator.enabled)
        putString("status", BackgroundTranslator.status)
        putString("english", BackgroundTranslator.lastEnglish)
        putString("turkish", BackgroundTranslator.lastTurkish)
      }
    }

    AsyncFunction("getScreenCaptureStatus") {
      Bundle().apply {
        putBoolean("hasFrame", ScreenCaptureFrames.latest != null)
        putString("error", ScreenCaptureFrames.lastError)
      }
    }

    AsyncFunction("recognizeLatestScreen") {
      val frame = ScreenCaptureFrames.latest
      if (frame.isNullOrEmpty()) ArrayList<Bundle>()
      else ScreenTextRecognizer.recognize(frame)
    }

    // OCR is local to the device; returns all detected blocks and bounding boxes.
    // Capture permission and frame acquisition are handled separately.
    AsyncFunction("recognizeScreenFrame") { base64Frame: String ->
      ScreenTextRecognizer.recognize(base64Frame)
    }

    AsyncFunction("registerConsole") { host: String, account: String, pin: String ->
      pairingBundle(ConsoleCredentials.register(context, host.trim(), account, pin.trim()))
    }

    AsyncFunction("getConsolePairing") { reference: String ->
      pairingBundle(ConsoleCredentials.inspect(context, reference))
    }

    AsyncFunction("getInstalledVersionName") {
      @Suppress("DEPRECATION")
      context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }

    AsyncFunction("getInstalledVersionLabel") {
      @Suppress("DEPRECATION")
      val info = context.packageManager.getPackageInfo(context.packageName, 0)
      @Suppress("DEPRECATION")
      val code = if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
      "v${info.versionName} ($code)"
    }

    AsyncFunction("readRecentTranslations") { RecentTranslations.read(context.noBackupFilesDir) }
    AsyncFunction("clearRecentTranslations") { RecentTranslations.clear(context.noBackupFilesDir) }

    AsyncFunction("isConsoleRegistered") { host: String ->
      val keys = runCatching { ConsoleCredentials.read(context, host.trim()) }.getOrNull()
      keys?.fill(0)
      keys != null
    }

    AsyncFunction("forgetConsole") { reference: String ->
      val status = RemotePlayService.status
      val identity = ConsoleCredentials.identityOf(context, reference)
      require(status.pairingReference != reference && (identity == null || status.consoleIdentity != identity)) {
        "PS5 kaydını silmeden önce çeviriyi durdurun."
      }
      ConsoleCredentials.remove(context, reference)
    }

    AsyncFunction("startSession") { host: String, args: RemotePlayArguments ->
      require(isConsoleIpv4(host)) { "Geçerli bir PS5 IPv4 adresi girin." }
      val reference = args.pairingReference ?: host
      val keys = ConsoleCredentials.read(context, reference)
        ?: error("Seçilen PS5'in eşleştirme kaydı bulunamadı.")
      keys.fill(0)
      RemotePlayService.start(context, host, reference, args.keepWifiAwake, args.settingsJson, args.manualAddress)
    }

    AsyncFunction("updateTranslation") { json: String -> RemotePlayService.configure(TranslationOptions.parse(json)) }

    AsyncFunction("getCloudStatus") { promise: Promise ->
      val app = context.applicationContext
      val db = TranslationArchive.get(app)
      db.reads.execute {
        try {
          val configured = GoogleKeyStore.read(app) != null
          promise.resolve(db.currentUsage().put("configured", configured)
            .put("status", if (configured) GoogleKeyStore.status else API_NOT_CONFIGURED).toString())
        } catch (_: Exception) {
          promise.reject("ERR_CLOUD_STATUS", "Google Cloud ayarları okunamadı.", null)
        }
      }
    }

    AsyncFunction("saveCloudKey") { key: String ->
      GoogleKeyStore.save(context.applicationContext, key)
      RemotePlayService.refreshCloud()
    }

    AsyncFunction("revealCloudKey") {
      GoogleKeyStore.read(context.applicationContext)
    }

    AsyncFunction("deleteCloudKey") {
      GoogleKeyStore.remove(context.applicationContext)
      RemotePlayService.refreshCloud()
    }

    AsyncFunction("testCloudConnection") { daily: Int, monthly: Int, promise: Promise ->
      val provider = GoogleCloudProvider(context.applicationContext, CloudLimits(
        daily.coerceIn(0, 10000000), monthly.coerceIn(0, 100000000)))
      provider.test().addOnCompleteListener { task ->
        provider.close()
        if (task.isSuccessful) promise.resolve("Google Cloud bağlı")
        else promise.reject("ERR_CLOUD_TEST", task.exception?.message ?: "Google Cloud isteği tamamlanamadı.", null)
      }
    }

    AsyncFunction("captureRemoteRegionPreview") {
      if (RemotePlayService.status.active) RemoteRegionPreview.capture() else null
    }

    AsyncFunction("getTranslationMetrics") { TranslationMetrics.snapshot().toString() }
    AsyncFunction("setScreenOcrDiagnostics") { enabled: Boolean -> ScreenOcrDiagnostics.configure(enabled) }
    AsyncFunction("getScreenOcrDiagnostics") { ScreenOcrDiagnostics.snapshot() }
    AsyncFunction("isScreenOcrDiagnosticsEnabled") { ScreenOcrDiagnostics.enabled }

    AsyncFunction("setGtaTrace") { enabled: Boolean -> GtaArchive.live.configure(enabled) }
    AsyncFunction("exportGtaTrace") { promise: Promise ->
      ArchiveTransferActivity.open(context, true, null, promise, GtaArchive.live.diagnostic())
    }
    AsyncFunction("getGtaSession") { GtaArchive.live.snapshot() }
    AsyncFunction("getGtaCounts") { promise: Promise ->
      val app = context.applicationContext
      val worker = TranslationArchive.get(app).lookups
      val gta = GtaArchive.get(app, worker)
      worker.execute {
        try { promise.resolve(gta.counts()) }
        catch (e: Exception) { promise.reject("ERR_GTA", "GTA arşivi okunamadı.", e) }
      }
    }

    AsyncFunction("getArchiveOverview") { promise: Promise ->
      val db = TranslationArchive.get(context)
      archiveTask(db, false, promise) {
        org.json.JSONObject().put("games", db.games()).put("bytes", db.byteSize()).toString()
      }
    }

    AsyncFunction("createArchiveGame") { name: String, promise: Promise ->
      val db = TranslationArchive.get(context)
      archiveTask(db, true, promise) { db.createGame(name) }
    }

    AsyncFunction("getArchivePage") { game: String, search: String, before: Double, promise: Promise ->
      val db = TranslationArchive.get(context)
      archiveTask(db, false, promise) { db.page(game, search, before.toLong()).toString() }
    }

    AsyncFunction("editArchiveRecord") { id: Double, translated: String, promise: Promise ->
      val db = TranslationArchive.get(context)
      archiveTask(db, true, promise) { db.edit(id.toLong(), translated); null }
    }

    AsyncFunction("deleteArchiveRecord") { id: Double, promise: Promise ->
      val db = TranslationArchive.get(context)
      archiveTask(db, true, promise) { db.delete(id.toLong()); null }
    }

    AsyncFunction("exportTranslationArchive") { game: String?, promise: Promise ->
      ArchiveTransferActivity.open(context, true, game, promise)
    }

    AsyncFunction("importTranslationArchive") { promise: Promise ->
      ArchiveTransferActivity.open(context, false, null, promise)
    }

    AsyncFunction("getLanguageModels") { promise: Promise ->
      LanguageModels.downloaded().addOnCompleteListener { task ->
        if (task.isSuccessful) promise.resolve(task.result.map { it.language }.sorted())
        else promise.reject("ERR_ML_MODEL", "Dil paketleri okunamadı.", task.exception)
      }
    }

    AsyncFunction("downloadLanguageModel") { language: String, promise: Promise ->
      LanguageModels.download(language).addOnCompleteListener { task ->
        if (task.isSuccessful) {
          RemotePlayService.refreshModels()
          promise.resolve()
        } else promise.reject("ERR_ML_MODEL", "Dil paketi indirilemedi. İnternet bağlantısını kontrol edin.", task.exception)
      }
    }

    AsyncFunction("removeLanguageModel") { language: String, promise: Promise ->
      check(!RemotePlayService.status.active && !BackgroundTranslator.enabled) { "Dil paketini kaldırmadan önce çeviriyi durdurun." }
      LanguageModels.remove(language).addOnCompleteListener { task ->
        if (task.isSuccessful) promise.resolve()
        else promise.reject("ERR_ML_MODEL", "Dil paketi kaldırılamadı.", task.exception)
      }
    }

    AsyncFunction("translateOffline") { text: String, source: String, target: String ->
      val from = TranslateLanguage.fromLanguageTag(source) ?: error("Kaynak dil desteklenmiyor.")
      val to = TranslateLanguage.fromLanguageTag(target) ?: error("Hedef dil desteklenmiyor.")
      val translator = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(from).setTargetLanguage(to).build())
      try {
        Tasks.await(translator.downloadModelIfNeeded(DownloadConditions.Builder().build()), 180, TimeUnit.SECONDS)
        Tasks.await(translator.translate(text), 12, TimeUnit.SECONDS).also { result ->
          RecentTranslations.record(context.noBackupFilesDir, listOf(text to result), source, target)
        }
      } finally { translator.close() }
    }

    AsyncFunction("stopSession") { RemotePlayService.stop(context) }

    AsyncFunction("getRemotePlayStatus") {
      val state = RemotePlayService.status
      Bundle().apply {
        putBoolean("active", state.active)
        putInt("overlayClients", ServerController.core.overlayClientCount())
        putString("host", state.host)
        putString("pairingReference", state.pairingReference)
        putString("consoleIdentity", state.consoleIdentity)
        putString("confirmedHost", state.confirmedHost)
        putDouble("historyRevision", RecentTranslations.revision.get().toDouble())
        putDouble("revision", state.revision.toDouble())
        putString("console", state.console)
        putString("session", state.session)
        putString("video", state.video)
        putString("ocr", state.ocr)
        putString("translation", state.translation)
        putString("english", state.english)
        putString("turkish", state.turkish)
        putString("error", state.error)
      }
    }

    AsyncFunction("getDiscoveryNetwork") {
      NetworkUtils.lan(context)?.let { "${it.network.networkHandle}/${it.address.hostAddress}/${it.prefix}" }
    }

    AsyncFunction("discoverConsoles") { timeoutMs: Int, previous: String?, identity: String? ->
      val result = ConsoleDiscovery.inspect(context, timeoutMs, previous, identity)
      val consoles = result.consoles.map { console ->
        Bundle().apply {
          putString("name", console.name)
          putString("host", console.host)
          putString("identity", console.identity)
          putString("state", if (console.standby) "standby" else "ready")
        }
      }
      Bundle().apply {
        putParcelableArrayList("consoles", ArrayList(consoles))
        putString("log", result.log)
        putString("summary", result.summary)
      }
    }

    AsyncFunction("copyConsoleDiscoveryLog") { text: String ->
      val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
      clipboard.setPrimaryClip(android.content.ClipData.newPlainText("PS5 Keşif Günlüğü", text))
    }

    // Temporary real-video path: open a separately installed Chiaki client.
    // The user pairs the PS5 in Chiaki. MediaProjection then captures its screen.
    // This is NOT an embedded Remote Play session or a headless stream.
    AsyncFunction("openExternalRemotePlay") {
      val packages = listOf("com.streetpea.chiaki4deck", "com.metallic.chiaki", "com.chiaki")
      val pm = context.packageManager
      val launch = packages.firstNotNullOfOrNull { packageName ->
        pm.getLaunchIntentForPackage(packageName)
      } ?: throw IllegalStateException(
        "Chiaki Android uygulaması bulunamadı. Önce uyumlu Chiaki istemcisini kurup PS5 eşleştirmesini orada yapın."
      )
      launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      context.startActivity(launch)
      true
    }

    AsyncFunction("getLocalIpAddress") {
      NetworkUtils.localIpv4(context)
    }

    // Starts the foreground service and waits (off the UI thread) until the port is open or failed.
    AsyncFunction("startTvServer") { port: Int ->
      require(port in 1024..65535) { "Port 1024–65535 aralığında olmalı" }
      val prefs = ServerPrefs(context)
      prefs.port = port
      val before = ServerController.core.snapshot().lastErrorAtMs
      SubtitleServerService.start(context)
      val deadline = System.currentTimeMillis() + 6000
      while (System.currentTimeMillis() < deadline) {
        val s = ServerController.core.snapshot()
        if (s.running && s.port == port) return@AsyncFunction toBundle(s)
        if (s.lastErrorAtMs > before && s.lastError?.startsWith("Port") == true) throw ServerStartException(s.lastError)
        Thread.sleep(100)
      }
      throw ServerStartException("Sunucu 6 saniye içinde başlamadı")
    }

    AsyncFunction("stopTvServer") {
      SubtitleServerService.stop(context)
      val deadline = System.currentTimeMillis() + 3000
      while (System.currentTimeMillis() < deadline && ServerController.core.isRunning()) Thread.sleep(50)
      toBundle(ServerController.core.snapshot())
    }

    AsyncFunction("setAllowedTvIp") { manual: Boolean, ip: String? ->
      ServerController.configure(context, manual, ip)
    }

    AsyncFunction("forgetPairedTv") { id: String ->
      ServerController.forgetTv(context, id)
    }

    AsyncFunction("selectPairedTv") { id: String ->
      ServerController.selectTv(context, id)
    }

    AsyncFunction("getTvClientCount") {
      ServerController.core.clientCount()
    }

    // Sends {"text":"..."} to every connected TV. Identical consecutive text is skipped unless force=true.
    AsyncFunction("sendSubtitle") { text: String, force: Boolean? ->
      val r = ServerController.core.send(text, force == true)
      Bundle().apply {
        putString(
          "status",
          when (r.status) {
            SendStatus.SENT -> "sent"
            SendStatus.DUPLICATE -> "duplicate"
            SendStatus.NO_CLIENTS -> "no_clients"
            SendStatus.NOT_RUNNING -> "not_running"
          },
        )
        putInt("clients", r.clients)
      }
    }

    AsyncFunction("setStartOnBoot") { enabled: Boolean ->
      ServerPrefs(context).startOnBoot = enabled
    }

    AsyncFunction("isIgnoringBatteryOptimizations") {
      val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
      pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    // Opens the system dialog asking to exempt the app from battery optimization.
    AsyncFunction("requestIgnoreBatteryOptimizations") {
      @SuppressLint("BatteryLife")
      val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
        .setData(Uri.parse("package:${context.packageName}"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      try {
        context.startActivity(intent)
      } catch (_: Throwable) {
        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
      }
    }
  }

  private fun pairingBundle(pairing: ConsolePairing) = Bundle().apply {
    putString("reference", pairing.reference)
    putString("identity", pairing.identity)
    putBoolean("registered", pairing.registered)
  }

  private fun archiveTask(db: TranslationArchive, write: Boolean, promise: Promise, action: () -> Any?) {
    val executor = if (write) db.writes else db.reads
    executor.execute {
      try { promise.resolve(action()) }
      catch (e: Exception) {
        val message = if (e is IllegalArgumentException || e is IllegalStateException) e.message
          else "Arşiv işlemi tamamlanamadı."
        promise.reject("ERR_ARCHIVE", message, null)
      }
    }
  }

  private fun toBundle(s: ServerSnapshot): Bundle = Bundle().apply {
    putDouble("revision", s.revision.toDouble())
    putBoolean("running", s.running)
    putInt("port", s.port)
    putString("allowedIp", s.allowedIp)
    putString("verifiedTvIp", ServerController.verifiedTvIp)
    putString("candidateIp", s.candidateIp)
    putString("lastKnownTvIp", ServerController.lastKnownTvIp)
    putString("localIp", ServerController.localIp)
    putBoolean("wifiConnected", ServerController.wifiConnected)
    putInt("clientCount", s.clients.size)
    putStringArrayList("clientIps", ArrayList(s.clients.map { it.address }))
    putString("lastSentText", s.lastSentText)
    putDouble("lastSentAtMs", s.lastSentAtMs.toDouble())
    putInt("lastSentClients", s.lastSentClients)
    putDouble("sentCount", s.sentCount.toDouble())
    putDouble("rejectedCount", s.rejectedCount.toDouble())
    putString("lastError", s.lastError)
    putDouble("lastErrorAtMs", s.lastErrorAtMs.toDouble())
    putDouble("startedAtMs", s.startedAtMs.toDouble())
  }
}
