package expo.modules.ps5translator

import expo.modules.ps5translator.core.TranslationQuality
import expo.modules.ps5translator.core.TranslationRetries
import android.content.Context
import android.media.Image
import android.os.Handler
import android.os.SystemClock
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import expo.modules.ps5translator.core.DetectedText
import expo.modules.ps5translator.core.FrameRect
import expo.modules.ps5translator.core.GtaPhoneDetector
import expo.modules.ps5translator.core.GtaPhoneGate
import expo.modules.ps5translator.core.RemoteDialogue
import expo.modules.ps5translator.core.LiveReading
import expo.modules.ps5translator.core.union
import expo.modules.ps5translator.core.ManualPhone
import expo.modules.ps5translator.core.PhoneReadingLock
import expo.modules.ps5translator.core.CaptionDelivery
import expo.modules.ps5translator.core.ScreenChat
import expo.modules.ps5translator.core.VehiclePlate
import expo.modules.ps5translator.core.overlap
import expo.modules.ps5translator.core.GtaMatch
import expo.modules.ps5translator.core.GameGlossary
import expo.modules.ps5translator.core.GameDialogue
import expo.modules.ps5translator.core.OverlayBox
import expo.modules.ps5translator.core.OverlayMessage
import expo.modules.ps5translator.core.OverlayLuma
import expo.modules.ps5translator.core.OverlayTracker
import expo.modules.ps5translator.core.PhoneScreen
import expo.modules.ps5translator.core.pixelCrop
import expo.modules.ps5translator.core.SendStatus
import expo.modules.ps5translator.core.SubtitleTracker
import expo.modules.ps5translator.core.SubtitleCaption
import expo.modules.ps5translator.core.CaptionLease
import expo.modules.ps5translator.core.TranslationAttempt
import expo.modules.ps5translator.core.TranslationAttempts
import expo.modules.ps5translator.core.cleanOcr
import expo.modules.ps5translator.core.memoryText
import expo.modules.ps5translator.core.OcrLine
import expo.modules.ps5translator.core.SmartOcr
import expo.modules.ps5translator.core.SmartOverlayTracker
import expo.modules.ps5translator.core.SmartPhoneTracker
import expo.modules.ps5translator.core.SmartSubtitleTracker
import expo.modules.ps5translator.core.SmartTextMatcher
import expo.modules.ps5translator.core.SmartTranslationCache
import expo.modules.ps5translator.core.TranslationCacheContext
import expo.modules.ps5translator.core.TvOverlayLayout
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import expo.modules.ps5translator.core.OcrFrame

internal data class RemotePlayOptions(val host: String, val keepWifiAwake: Boolean, val translation: TranslationOptions)

/** OCR results, cache and publication are serialized on the Remote Play worker. */
internal class RemoteSubtitlePipeline(
  private val context: Context,
  private val handler: Handler,
  private var options: TranslationOptions,
  private val update: ((RemotePlayStatus) -> RemotePlayStatus) -> Unit,
) {
  private val callbackExecutor = Executor { handler.post(it) }
  private val ocrWorker = Executors.newSingleThreadExecutor { work -> Thread(work, "remote-play-ocr") }
  private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
  private val archive = TranslationArchive.get(context)
  private val gtaArchive = GtaArchive.get(context.applicationContext, archive.lookups)

  private val session = GtaArchive.beginSession()
  private data class LocalResult(val text: String, val learned: Boolean)
  private fun lookupDialogue(key: ArchiveKey, ticket: Int): LocalResult? {
    if (key.engine == "package") gtaArchive.requirePackage()
    val match = gtaArchive.lookup(key.source)
    if (session.tracing) session.event("SQL_"+match.kind,ticket)
    return match.text?.let { LocalResult(it, match.kind=="learned") }
  }

  private var ticket = 0
  // Local correlation only. Source strings stay inside the existing pipeline.
  private val visibleTickets = HashMap<String, Int>()
  private fun bindTicket(source: String, request: Int) {
    if (!session.tracing) return
    val key = memoryText(source)
    visibleTickets[key] = request
    val age = detectedAt[key]?.let { ((System.nanoTime()-it)/1000000).toInt() } ?: -1
    session.event("LOOKUP",request,effectiveMode.ordinal,age)
  }
  private fun traceDelivery(source: String, row: Long) {
    if (!session.tracing) return
    val key = memoryText(source)
    val age = detectedAt[key]?.let { ((System.nanoTime()-it)/1000000).toInt() } ?: -1
    session.event("TV_ROW",visibleTickets[key] ?: 0,row.toInt(),age)
  }
  private fun tracePanel(r: FrameRect) {
    if (session.tracing) session.event("PANEL",(r.x*1000).toInt(),(r.y*1000).toInt(),
      (r.w*1000).toInt(),(r.h*1000).toInt())
  }
  private val observations = HashSet<String>()
  private val lowConfidence = LinkedHashSet<String>()
  private var fallbackPanel: FrameRect? = null
  private var lastHint: FrameRect? = null
  private var checkHandset = false
  private var fallbackSeen = 0L

  private fun checkLearning(text: String, confidence: Float) {
    if (confidence <= 0 || !confidence.isFinite()) return
    val key = cleanOcr(text)
    if (confidence < .58f) {
      if (lowConfidence.size >= 64) lowConfidence.remove(lowConfidence.first())
      lowConfidence.add(key)
    } else lowConfidence.remove(key)
  }

  private fun learn(source: String, text: String, id: Int) {
    session.translated(id)
    if (lowConfidence.any { it.length >= 3 && source.contains(it) }) {
      session.invalid()
      return
    }
    archive.lookups.execute {
      runCatching { gtaArchive.save(source, text, session, id) }.onFailure {
        session.failed()
        android.util.Log.w("GtaArchive", "GTA write failed", it)
      }
    }
  }

  private var archiveRevision = archive.revision.get()
  private var provider = options.engine.provider(context, options.cloudLimits)
  private var glossary = GameGlossary(options.glossary)
  private var tracker = SubtitleTracker(options.intervalMs, options.confirmations)
  private var smartTracker = SmartSubtitleTracker(options.intervalMs, options.confirmations)
  private val overlay = OverlayTracker()
  private val smartOverlay = SmartOverlayTracker()
  private val gtaDetector = GtaPhoneDetector()
  private val gta = GtaPhoneGate()
  private val manual = ManualPhone()
  private val reading = PhoneReadingLock()
  private val chatRead = LiveReading()
  private val captionRead = LiveReading()
  private val screenRead = LiveReading()
  private var nextSearch = 0L
  private var cropEvidence = false

  private fun stableRows(frame: OcrFrame, panel: FrameRect?, raw: List<DetectedText>): List<DetectedText> {
    cropEvidence = panel == null
    val fixed = chatRead.phone(frame, panel, raw)
    if (fixed != raw) session.event("ROW_HOLD",raw.size,fixed.size)
    return fixed
  }
  private val delivery = CaptionDelivery()
  private val phone = PhoneScreen()
  private val smartPhone = SmartPhoneTracker(stableChat = true)
  private var lastChatSources: List<String>? = null
  private val phoneLayout = TvOverlayLayout.PhoneLayout()
  private val hud = HudFilter()
  private val cache = object : LinkedHashMap<String, String>(128, .75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 180
  }
  private val smartCache = SmartTranslationCache()
  private val inFlight = TranslationAttempts(
    if (options.system == TranslationSystem.SMART) (if (options.cloudEnabled) 3 else 4) else 2,
  )
  private val retries = TranslationRetries()
  private val failed = HashMap<String, Long>()
  private val detectedAt = HashMap<String, Long>()
  private var glossaryVersion = version()
  private var lastScene: OverlayLuma? = null
  private var lastLayoutInputs = emptyList<OverlayBox>()
  private var lastLayout = emptyList<OverlayBox>()
  private var tvOverlayExpires = 0L
  @Volatile private var closed = false
  private var ocrBusy = false
  private var modelReady = false
  private var packageOnly = false
  private val unresolved = HashSet<String>()
  private var preparing = false
  @Volatile private var scanEpoch = 0L
  private var translationEpoch = 0L
  private var lastScanAt = 0L
  private var videoWidth = 1280
  private var videoHeight = 720
  private var caption: SubtitleCaption? = null
  private val captionLease = CaptionLease()
  private var previousOverlay = emptyList<OverlayBox>()
  private val tick = Runnable { reconcile() }

  private data class SubtitleRead(val text: String, val reliable: Boolean)

  private fun version(): String {
    val bytes = java.security.MessageDigest.getInstance("SHA-256").digest(
      options.glossary.joinToString("\u0000") { it.source + "\u0001" + it.target }.toByteArray(Charsets.UTF_8),
    )
    return (if (options.engine == EngineId.OFFLINE) "v420-" else "v3-") + bytes.joinToString("") { "%02x".format(it) }.take(24)
  }

  private fun archiveVersion(source: String): String =
    if (options.engine == EngineId.OFFLINE && GameDialogue.needsFreshOfflineEntry(source))
      "25-$glossaryVersion" else glossaryVersion

  fun prepare() {
    if (closed || modelReady || preparing) return
    packageOnly = options.packageMode && (!options.cloudEnabled || !provider.available)
    if (packageOnly) {
      update { it.copy(ocr = "Görüntü bekleniyor", translation = engineReady()) }
      return
    }
    if (!provider.available) {
      update { it.copy(ocr = "Bekliyor", translation = API_NOT_CONFIGURED) }
      return
    }
    preparing = true
    val active = provider
    update { it.copy(ocr = "Görüntü bekleniyor", translation = if (options.engine == EngineId.OFFLINE) "ML Kit modeli hazırlanıyor" else engineReady()) }
    active.prepare().addOnCompleteListener(callbackExecutor) { task ->
      if (closed || provider !== active) return@addOnCompleteListener
      preparing = false
      modelReady = task.isSuccessful
      update { it.copy(translation = if (modelReady) engineReady() else task.exception?.message?.take(160) ?: "Dil paketi hazırlanamadı.") }
      if (modelReady) { failed.clear(); reconcile() }
    }
  }

  private fun engineReady() = when {
    options.engine == EngineId.OFFLINE -> "ML Kit hazır"
    !options.packageMode -> "Google Cloud hazır"
    !options.packageGoogle -> "Hazır Paket · Çevrimdışı"
    packageOnly -> "Hazır Paket · Google anahtarı yok"
    else -> "Hazır Paket · Google destekli"
  }

  // Keep an offline miss out of the queue only while the corresponding row stays visible.
  private fun localMiss(id: String, attempt: TranslationAttempt, error: Boolean) {
    inFlight.finish(id, attempt)
    unresolved.add(id)
    session.event(if (error) "PACKAGE_ERROR" else "PACKAGE_MISS",attempt.ticket)
    if (error) update { it.copy(translation = "Hazır Paket okunamadı") }
    reconcile()
  }

  fun refreshCloud() {
    if (options.cloudEnabled) configure(options, changedKey = true)
  }

  private fun smartCacheContext() = TranslationCacheContext(
    sourceLang = options.sourceLang,
    targetLang = options.targetLang,
    engine = options.engineKey,
    glossaryVersion = glossaryVersion,
    gameId = options.archive.gameId,
    generalArchive = options.archive.general,
    shareEngines = options.archive.shareEngines,
  )

  fun configure(next: TranslationOptions, changedKey: Boolean = false) {
    if (next == options && !changedKey) return
    // While the handset owns the screen, changing the return mode is not a
    // scene change. Keep the row identities, pending work and the TV layer.
    if (!changedKey && !manualMode && next.mode != TranslationMode.PHONE && gta.screen != null &&
      next.copy(mode=options.mode, region=options.region, exclusions=options.exclusions) == options) {
      options = next
      session.event("RETURN_MODE",next.mode.ordinal)
      return
    }
    // A subtitle-only edit cannot invalidate a running spatial mode.
    if (!changedKey && options.mode != TranslationMode.SUBTITLE && next.mode == options.mode &&
      next.copy(region = options.region, exclusions = options.exclusions) == options) {
      options = next
      return
    }
    val engineChanged = changedKey || next.engineKey != options.engineKey || next.packageGoogle != options.packageGoogle || next.cloudLimits != options.cloudLimits
    val systemChanged = next.system != options.system
    val langChanged = next.sourceLang != options.sourceLang || next.targetLang != options.targetLang
    if (engineChanged || systemChanged || langChanged || next.glossary != options.glossary || next.archive != options.archive) {
      translationEpoch++
      cache.clear()
      smartCache.clear()
      inFlight.clear()
      retries.clear()
      failed.clear()
      unresolved.clear()
      glossary = GameGlossary(next.glossary)
    }
    options = next
    inFlight.setLimit(
      if (next.system == TranslationSystem.SMART) (if (next.cloudEnabled) 3 else 4) else 2,
    )
    glossaryVersion = version()
    resetStream()
    update { it.copy(english = "", turkish = "", ocr = "Görüntü bekleniyor") }
    if (engineChanged) {
      provider.close()
      provider = next.engine.provider(context, next.cloudLimits)
      modelReady = false
      preparing = false
    }
    prepare()
  }

  // Keep the user's selection intact across temporary switches and stream resets.
  private val effectiveMode get() = gta.resolveMode(options.mode)
  private val manualMode get() = options.mode == TranslationMode.PHONE
  private val smartMode get() = manualMode || options.system == TranslationSystem.SMART || gta.screen != null || fallbackPanel != null
  private val fullScreen get() = effectiveMode == TranslationMode.FULLSCREEN
  private val phoneMode get() = effectiveMode == TranslationMode.PHONE
  private val scanInterval get() = if (fullScreen) maxOf(options.intervalMs, 500) else options.intervalMs

  private fun probeDue(now: Long) = options.mode != TranslationMode.PHONE && gta.due(now)

  fun needsFrame(now: Long): Boolean = !closed && (probeDue(now) || ocrDue(now))

  private fun ocrDue(now: Long): Boolean {
    val interval = when (effectiveMode) {
      TranslationMode.PHONE -> 200L
      TranslationMode.FULLSCREEN -> scanInterval
      TranslationMode.SUBTITLE -> if (smartMode)
        RemoteDialogue.interval(options.intervalMs,smartTracker.nextScanInterval(now),smartTracker.recentlyRead(now))
      else RemoteDialogue.interval(options.intervalMs,tracker.nextScanInterval(now),tracker.recentlyRead(now))
    }
    return !ocrBusy && !gta.uncertain && (checkHandset || lastScanAt == 0L || now - lastScanAt >= interval)
  }

  fun process(image: Image) {
    if (closed) return
    val now = SystemClock.elapsedRealtime()
    if (probeDue(now)) {
      val bounds = image.cropRect
      val y = image.planes[0]
      val prior = gta.screen
      val hit = gtaDetector.detect(y.buffer, bounds.width(), bounds.height(), y.rowStride,
        y.pixelStride, bounds.left, bounds.top)
      lastHint = hit?.takeIf { it.score >= 2 && it.continuity>=80 && (it.edges || it.frame) }?.screen
        ?: gtaDetector.proposal
      // Borderless phones can lose both rails at rest. Require real strokes
      // of a previously read message before suppressing a close vote.
      val readingVisible = if (prior!=null && gta.uncertain && (hit==null || hit.score<3)) {
        val p=if (cropEvidence) prior else FrameRect(0.0,0.0,1.0,1.0)
        chatRead.visible(SubtitleRegion(p.x,p.y,p.w,p.h).crop(image))
      } else false
      if (readingVisible) {
        gta.retainReading(now)
        session.event("PHONE_INK")
      } else if (gta.observeFrame(hit,now,gtaDetector)) session.event("PHONE_EDGES")
      if (session.tracing) {
        val votes = if (hit == null) 0 else (if(hit.frame) 1 else 0) + (if(hit.edges) 2 else 0) +
          (if(hit.status) 4 else 0) + (if(hit.bubbles) 8 else 0)
        session.event(gtaDetector.reason,votes,hit?.continuity ?: 0,if (gta.uncertain) 1 else 0,if (gta.screen!=null) 1 else 0)
      }
      if ((prior == null) != (gta.screen == null)) {
        session.event(if (prior==null) "PHONE_IN" else "PHONE_OUT",options.mode.ordinal)
        val panel = fallbackPanel
        val active = gta.screen
        if (panel != null && active != null && panel.overlap(active) >= .70) {
          // Promote the already visible full-screen chat in place. Invalidate
          // old full-frame OCR, but never cancel the same message in flight.
          scanEpoch++
          fallbackPanel = null
          nextPhoneAudit = 0L
          lastScanAt = 0L
          overlay.clear()
          smartOverlay.clear()
          lastScene = null
          lastLayoutInputs = emptyList()
          lastLayout = emptyList()
          session.event("CHAT_HANDOFF")
          reconcile()
        } else {
          resetRecognition()
          update { it.copy(english = "", turkish = "", ocr = "Görüntü bekleniyor",
            translation = if (modelReady) engineReady() else it.translation) }
        }
        gta.screen?.let { tracePanel(it) }
      } else if (gta.screen != prior) {
        gta.screen?.let { tracePanel(it) }
        if (prior != null && gta.screen?.distance(prior)?.let { it>.10 } == true) {
          scanEpoch++
          nextPhoneAudit = 0
          lastScanAt = 0L
        }
        reconcile()
      }
    }
    if (!ocrDue(now)) return
    val frameStarted = System.nanoTime()
    if (phoneMode && !manualMode) { processPhone(image, frameStarted); return }
    // Never wait for an automatic entry vote when the user requested Phone.
    val zoom = if (manualMode) manual.zoom else null
    if (manualMode && zoom == null) {
      val bounds = image.cropRect
      val y = image.planes[0]
      val hit = gtaDetector.detect(y.buffer,bounds.width(),bounds.height(),y.rowStride,
        y.pixelStride,bounds.left,bounds.top)
      lastHint = hit?.takeIf { it.score >= 2 || it.content }?.screen ?: gtaDetector.proposal
    }
    val rescue = checkHandset && !fullScreen
    checkHandset = false
    val screen = fullScreen || rescue || manualMode
    val hint = if (rescue) gtaDetector.proposal else lastHint
    val boundsWidth = image.cropRect.width()
    val boundsHeight = image.cropRect.height()
    val frame = if (zoom != null) SubtitleRegion(zoom.x,zoom.y,zoom.w,zoom.h).crop(image)
      else if (screen) SubtitleRegion(0.0, 0.0, 1.0, 1.0).crop(image)
      else options.region.crop(image, options.exclusions)
    // A failed handset search cannot push back the normal caption scan.
    if (!rescue) lastScanAt = SystemClock.elapsedRealtime()
    if (manualMode && zoom == null && gta.screen != null && smartPhone.visible().isNotEmpty() &&
        reading.unchanged(frame,now)) {
      manual.clear()
      return
    }
    ocrBusy = true
    val request = scanEpoch
    ocrWorker.execute {
      if (closed || request != scanEpoch) {
        handler.post { ocrBusy = false }
        return@execute
      }
      try {
        val recognition = if (screen) frame.enlargeForText(handset = zoom != null) else frame
        val input = InputImage.fromByteArray(recognition.nv21, recognition.width, recognition.height, 0, InputImage.IMAGE_FORMAT_NV21)
        val ocrStarted = System.nanoTime()
        TranslationMetrics.record("framePreparation", frameStarted)
        recognizer.process(input).addOnCompleteListener({ work -> work.run() }) { task ->
          val completedAt = System.nanoTime()
          handler.post {
            ocrBusy = false
            if (closed || request != scanEpoch) return@post
            if (task.isSuccessful) {
              TranslationMetrics.recordDuration("ocr", completedAt - ocrStarted)
              TranslationMetrics.record("ocrDelivery", completedAt)
              if (manualMode) readManual(task.result,frame,recognition,frameStarted,hint,zoom,boundsWidth,boundsHeight)
              else if (rescue) recoverHandset(task.result,frame,recognition,frameStarted,hint)
              else onRecognition(task.result, frame, recognition, frameStarted, hint)
            } else update { it.copy(ocr = "OCR kareyi okuyamadı") }
          }
        }
      } catch (_: Exception) {
        handler.post {
          ocrBusy = false
          if (!closed && request == scanEpoch) update { it.copy(ocr = "OCR kareyi işleyemedi") }
        }
      }
    }
  }

  private var dialogue = expo.modules.ps5translator.core.DialogueWindow()
  private var nextPhoneAudit = 0L

  private fun processPhone(image: Image, frameStarted: Long) {
    val now = SystemClock.elapsedRealtime()
    lastScanAt = now
    val handset = gta.screen
    val signature = image.phoneSignature(handset)
    val useSmart = smartMode
    val change = if (useSmart) smartPhone.inspect(signature, now, handset != null) else phone.inspect(signature, now)
    // A detected handset is already a small ROI. Do not fragment a bubble
    // further or include moving scenery in its change signature.
    val scan = if (now >= nextPhoneAudit || (handset != null && change != null))
      PhoneScreen.Scan(signature, emptyList()) else change
    TranslationMetrics.record("phoneProbe", frameStarted)
    if (scan == null) return
    val reader = if (useSmart) runCatching { image.chatGrid(handset) }.getOrNull() else null
    val chatLines = mutableListOf<OcrLine>()
    val regions = if (scan.full) listOf(FrameRect(0.0, 0.0, 1.0, 1.0)) else scan.regions
    val bounds = image.cropRect
    val captures = regions.map { region ->
      if (handset != null) {
        return@map region to SubtitleRegion(handset.x, handset.y, handset.w, handset.h).crop(image)
      }
      val crop = region.pixelCrop(bounds.width(), bounds.height())
      val frame = SubtitleRegion(region.x, region.y, region.w, region.h).crop(image)
      FrameRect(crop.left.toDouble() / bounds.width(), crop.top.toDouble() / bounds.height(),
        frame.width.toDouble() / bounds.width(), frame.height.toDouble() / bounds.height()) to frame
    }
    val request = scanEpoch
    val results = mutableListOf<DetectedText>()
    ocrBusy = true
    fun finish(success: Boolean) {
      ocrBusy = false
      if (closed || request != scanEpoch) return
      if (!success) {
        lastChatSources = null
        update { it.copy(ocr = "Telefon modu metni okuyamadı") }
        return
      }
      if (scan.full) nextPhoneAudit = SystemClock.elapsedRealtime() + 5000L
      videoWidth = bounds.width()
      videoHeight = bounds.height()
      if (useSmart) {
        val ctx = smartCacheContext()
        if (reader != null) results += reader.messages(chatLines)
        session.event("CHAT_OCR",chatLines.size,results.size,if(scan.full) 1 else 0)
        val messages = if (handset!=null && scan.full) stableRows(captures.single().second,null,results) else results
        smartPhone.observe(scan, messages, SystemClock.elapsedRealtime(), cacheLookup = { smartCache.lookup(ctx, it) })
        val ready = smartPhone.visible()
        val sources = ready.map { it.source }
        if (sources != lastChatSources) {
          lastChatSources = sources
          rememberDetections(sources, frameStarted)
          update { it.copy(ocr = "Telefon modu · ${ready.size} blok", english = sources.joinToString(" · ").take(420)) }
        }
      } else {
        phone.observe(scan, results, SystemClock.elapsedRealtime())
        val ready = phone.visible()
        rememberDetections(ready.map { it.source }, frameStarted)
        update { it.copy(ocr = "Telefon modu · ${ready.size} blok", english = ready.joinToString(" · ") { msg -> msg.source }.take(420)) }
      }
      reconcile()
    }
    fun recognize(index: Int) {
      if (index == captures.size) { finish(true); return }
      val (region, frame) = captures[index]
      ocrWorker.execute {
        if (closed || request != scanEpoch) {
          handler.post { finish(false) }
          return@execute
        }
        val started = System.nanoTime()
        try {
          val input = frame.enlargeForText(handset = handset != null)
          recognizer.process(InputImage.fromByteArray(input.nv21, input.width, input.height, 0, InputImage.IMAGE_FORMAT_NV21))
            .addOnCompleteListener(callbackExecutor) { task ->
              if (closed || request != scanEpoch || !task.isSuccessful) { finish(false); return@addOnCompleteListener }
              TranslationMetrics.record(if (scan.full) "phoneFullOcr" else "phoneRegionOcr", started)
              results += screenText(task.result, input.width, input.height, null, region, if (reader != null) chatLines else null)
              recognize(index + 1)
            }
        } catch (_: Exception) {
          handler.post { finish(false) }
        }
      }
    }
    recognize(0)
  }

  private fun readManual(result: Text, frame: OcrFrame, input: OcrFrame, started: Long,
                         hint: FrameRect?, zoom: FrameRect?, width: Int, height: Int) {
    val lines = mutableListOf<OcrLine>()
    val local = if (zoom == null) null else FrameRect(0.0,0.0,1.0,1.0)
    screenText(result,input.width,input.height,null,local,lines)
    val prior = gta.screen
    val chat = if (zoom == null) {
      manual.read(frame,lines.filterNot { rejectPlate(it.text,it.rect,frame) },hint,prior)
    } else {
      val rows = lines.filterNot { RemoteDialogue.isPrompt(it.text,RemoteDialogue.project(it.rect,zoom)) ||
        rejectPlate(it.text,it.rect,frame,zoom) }
      ScreenChat.separate(frame,rows,local,null)?.copy(panel=zoom)
    }
    session.event("MANUAL_OCR",lines.size,chat?.messages?.size ?: 0,if (zoom!=null) 1 else 0)
    if (chat == null) {
      if (prior!=null && chatRead.visible(frame)) {
        session.event("MANUAL_HOLD")
        manual.clear()
        return
      }
      if (manual.miss(hint ?: prior, zoom!=null) && prior != null) {
        session.event("PHONE_OUT",options.mode.ordinal)
        resetStream()
        update { it.copy(ocr="Telefon mesajları aranıyor",english="",turkish="") }
      } else if (prior == null) update { it.copy(ocr="Telefon mesajları aranıyor") }
      return
    }
    manual.clear()
    val now = SystemClock.elapsedRealtime()
    reading.remember(frame,chat.panel.takeIf { zoom==null },now)
    if (prior == null) session.event("PHONE_IN",options.mode.ordinal,2)
    if (prior == null || prior.distance(chat.panel)>.009 || kotlin.math.abs(prior.w-chat.panel.w)>.015 ||
        kotlin.math.abs(prior.h-chat.panel.h)>.018) {
      gta.adopt(chat,now)
      tracePanel(chat.panel)
    }
    videoWidth = width
    videoHeight = height
    val ctx = smartCacheContext()
    smartPhone.observe(null,stableRows(frame,chat.panel.takeIf { zoom==null },chat.messages),now,
      cacheLookup={ smartCache.lookup(ctx,it) })
    val sources = smartPhone.visible().map { it.source }
    if (sources != lastChatSources) {
      lastChatSources = sources
      rememberDetections(sources,started)
      update { it.copy(ocr="Telefon · ${sources.size} blok",english=sources.joinToString(" · ").take(420)) }
    }
    reconcile()
  }

  // A corner prompt can survive when a bright or dark bezel defeats the
  // small probe. In Subtitle mode verify a phone using the same independent
  // full-resolution OCR and geometry as Full Screen. Never publish the HUD.
  private fun recoverHandset(result: Text, frame: OcrFrame, recognition: OcrFrame, started: Long, hint: FrameRect?) {
    val lines = mutableListOf<OcrLine>()
    screenText(result,recognition.width,recognition.height,null,chat=lines)
    val chat = ScreenChat.separate(frame,lines,hint,null)
      ?: manual.recover(frame,lines,result.textBlocks.flatMap { it.lines }.any { line ->
        val b=line.boundingBox ?: return@any false
        RemoteDialogue.phoneHint(line.text,FrameRect(b.left.toDouble()/recognition.width,
          b.top.toDouble()/recognition.height,b.width().toDouble()/recognition.width,b.height().toDouble()/recognition.height))
      })
    session.event("PHONE_SEARCH",lines.size,chat?.messages?.size ?: 0)
    if (chat == null) return
    val now = SystemClock.elapsedRealtime()
    gta.adopt(chat,now)
    resetRecognition()
    session.event("PHONE_IN",options.mode.ordinal,1)
    tracePanel(chat.panel)
    videoWidth = frame.width
    videoHeight = frame.height
    val ctx = smartCacheContext()
    smartPhone.observe(null,stableRows(frame,chat.panel,chat.messages),now,cacheLookup={ smartCache.lookup(ctx,it) })
    val sources = smartPhone.visible().map { it.source }
    rememberDetections(sources,started)
    update { it.copy(ocr = "Telefon modu · ${sources.size} blok",english = sources.joinToString(" · ").take(420),turkish = "") }
    reconcile()
  }

  private fun onRecognition(result: Text, frame: OcrFrame, recognition: OcrFrame, frameStarted: Long, hint: FrameRect?) {
    val comparison = System.nanoTime()
    val now = SystemClock.elapsedRealtime()
    if (fullScreen) {
      videoWidth = frame.width
      videoHeight = frame.height
      val diagnostic = ScreenOcrDiagnostics.begin(frame.width, frame.height, recognition.width, recognition.height)
      val lines = mutableListOf<OcrLine>()
      screenText(result, recognition.width, recognition.height, diagnostic, chat = lines)
      val separated = ScreenChat.separate(frame,lines,hint,fallbackPanel)
      val beforePanel = fallbackPanel
      if (separated != null) {
        if (beforePanel==null) session.event("SCREEN_CHAT_START")
        fallbackSeen = now
        val next = separated.panel
        if (next!=beforePanel) tracePanel(next)
        fallbackPanel = beforePanel?.takeIf { it.distance(next)<.009 &&
          kotlin.math.abs(it.w-next.w)<.014 && kotlin.math.abs(it.h-next.h)<.018 } ?: next
        val ctx=smartCacheContext()
        smartPhone.observe(null,stableRows(frame,separated.panel,separated.messages),now,cacheLookup = {
          if (smartMode) smartCache.lookup(ctx,it) else cache[memoryText(it)]
        })
        session.event("SCREEN_CHAT",lines.size,separated.messages.size,separated.others.size)
      } else if (beforePanel != null && chatRead.visible(frame)) {
        fallbackSeen=now
        session.event("SCREEN_HOLD")
      } else if (beforePanel != null && now-fallbackSeen >= maxOf(850L,scanInterval+100)) {
        fallbackPanel = null
        smartPhone.clear()
        chatRead.clear()
        reading.clear()
        session.event("SCREEN_CHAT_END")
      }
      if ((fallbackPanel == null) != (beforePanel == null)) {
        overlay.clear()
        smartOverlay.clear()
        lastLayoutInputs = emptyList()
        lastLayout = emptyList()
      }
      val other = separated?.others ?: lines
      val remaining = other.filterNot { line ->
        val inPanel = fallbackPanel?.let { line.rect.overlap(it)>.65 } == true
        inPanel || rejectPlate(line.text,line.rect,frame)
      }
      val rejected = if (diagnostic != null) JSONArray() else null
      val groupedRows = SmartOcr.group(remaining,rejected?.let { rows ->
        { line,reason -> rows.put(ScreenOcrDiagnostics.text(line.text,line.rect).put("state",reason)); Unit }
      })
      val detected = screenRead.screen(groupedRows)
      diagnostic?.put("rejected",rejected)
      session.event("SCREEN_OCR",lines.size,detected.size,remaining.size)
      val luminance = OverlayLuma(frame.nv21, frame.width, frame.height)
      val previous = lastScene
      if (smartMode) {
        smartOverlay.observe(detected, now, screenTtl, previous != null && luminance.sceneChanged(previous)) { rect ->
          previous != null && luminance.changedAt(previous, rect)
        }
      } else {
        overlay.observe(detected, now, screenTtl, previous != null && luminance.sceneChanged(previous)) { rect ->
          previous != null && luminance.changedAt(previous, rect)
        }
      }
      lastScene = luminance
      diagnostic?.let {
        val grouped = JSONArray()
        for ((index, block) in detected.withIndex()) {
          grouped.put(ScreenOcrDiagnostics.text(block.text, block.rect)
            .put("state", if (index >= 24) "track_limit" else "candidate"))
        }
        val tracked = JSONArray()
        if (smartMode) {
          val ctx = smartCacheContext()
          smartOverlay.alive(now, screenTtl).forEach { item ->
            tracked.put(ScreenOcrDiagnostics.text(item.text, item.rect).put("id", item.id)
              .put("seenInLatestFrame", smartOverlay.seenInLatestFrame(item))
              .put("translationReady", smartCache.lookup(ctx, item.text) != null)
              .put("translationPending", item.canonicalKey in inFlight))
          }
        } else {
          overlay.alive(now, screenTtl).forEach { item ->
            tracked.put(ScreenOcrDiagnostics.text(item.text, item.rect).put("id", item.id)
              .put("seenInLatestFrame", overlay.seenInLatestFrame(item))
              .put("translationReady", item.normalized in cache).put("translationPending", item.normalized in inFlight))
          }
        }
        it.put("grouped", grouped).put("tracked", tracked)
        ScreenOcrDiagnostics.record(it)
      }
      rememberDetections(detected.map { it.text } + smartPhone.visible().map { it.source }, frameStarted)
      update { it.copy(ocr = "Tam ekran · ${detected.size} blok", english = detected.joinToString(" · ") { block -> block.text }.take(420)) }
    } else {
      val reading = subtitleText(result, frame, now)
      // Only a normal crop can arm a recovery scan. A failed search always
      // returns to subtitle reading even if the same weak shape persists.
      if (reading == null && gtaDetector.proposal != null) checkHandset = true
      // Some standing views never produce even an outline. Search outside
      // the subtitle crop only in idle slots, never while dialogue is live.
      if (reading == null && caption==null && now>=nextSearch &&
          !tracker.recentlyRead(now) && !smartTracker.recentlyRead(now)) {
        checkHandset=true
        nextSearch=now+1500L
      }
      // A weak outline or repeated controller prompt should not consume
      // the next available OCR slot during active speech.
      if (reading != null && reading.reliable) checkHandset = false
      session.event("SUBTITLE_OCR",result.textBlocks.size,reading?.text?.length ?: 0,if(reading?.reliable==true) 1 else 0)
      if (smartMode) {
        val changed = smartTracker.observe(reading?.text.orEmpty(), now, reliable = reading?.reliable == true)
        if (changed) recordAcceptance(smartTracker.confirmationMs)
        rememberDetections(listOf(smartTracker.text, smartTracker.translationSource(now, options.ttlMs)).filter(String::isNotEmpty), frameStarted)
        update { it.copy(ocr = if (reading == null) "Altyazı aranıyor" else "Altyazı okunuyor",
          english = if (changed) smartTracker.text else it.english) }
      } else {
        val changed = tracker.observe(reading?.text.orEmpty(), now, reliable = reading?.reliable == true)
        if (changed) recordAcceptance(tracker.confirmationMs)
        rememberDetections(listOf(tracker.text, tracker.translationSource(now, options.ttlMs)).filter(String::isNotEmpty), frameStarted)
        update { it.copy(ocr = if (reading == null) "Altyazı aranıyor" else "Altyazı okunuyor",
          english = if (changed) tracker.text else it.english) }
      }
    }
    TranslationMetrics.record("comparison", comparison)
    reconcile()
  }

  private fun recordAcceptance(delay: Long) {
    TranslationMetrics.recordDuration("stability", TimeUnit.MILLISECONDS.toNanos(delay))
    session.event("CUE_ACCEPT",delay.toInt(),options.confirmations)
  }

  private val minConfidence get() = (0.68 - 0.46 * options.sensitivity).toFloat()
  private val screenTtl get() = maxOf(options.ttlMs, scanInterval * 2 + 150)

  private fun screenText(result: Text, width: Int, height: Int, diagnostic: JSONObject?,
                         region: FrameRect? = null, chat: MutableList<OcrLine>? = null): List<DetectedText> {
    val raw = if (diagnostic != null) JSONArray() else null
    val rejected = if (diagnostic != null) JSONArray() else null
    fun normalized(bounds: android.graphics.Rect?): FrameRect? {
      if (bounds == null) return null
      val x = bounds.left.coerceIn(0, width) / width.toDouble()
      val y = bounds.top.coerceIn(0, height) / height.toDouble()
      val w = bounds.right.coerceIn(0, width) / width.toDouble() - x
      val h = bounds.bottom.coerceIn(0, height) / height.toDouble() - y
      if (w <= 0 || h <= 0) return null
      return if (region == null) FrameRect(x, y, w, h)
      else FrameRect(region.x + x * region.w, region.y + y * region.h, w * region.w, h * region.h)
    }
    val full = FrameRect(0.0,0.0,1.0,1.0)
    val candidates = result.textBlocks.flatMapIndexed { group, block ->
      val lines = if (diagnostic != null) JSONArray() else null
      raw?.put(ScreenOcrDiagnostics.text(block.text, normalized(block.boundingBox)).put("lines", lines))
      block.lines.mapNotNull { line ->
        val bounds = line.boundingBox
        val original = normalized(bounds)
        // A phone crop is already local. Its bottom-right words are messages.
        val filtered = original?.let {
          if (region == null) readLine(line,it,full,width,height)
          else RemoteDialogue.Line(line.text,it,line.confidence)
        }
        val rect = filtered?.box
        val confidence = line.confidence
        val reason = when {
          bounds == null || original == null -> "invalid_bounds"
          rect == null -> "controller_prompt"
          bounds.height() < 4 -> "below_minimum_height"
          // Low-confidence short fragments are often icons. Keep plausible words
          // so dark or tiny chat text returned by ML Kit can still reach the TV.
          confidence > 0 && confidence < minConfidence &&
            (confidence < .15f || line.text.count(Char::isLetter) < 3) -> "low_confidence_fragment"
          else -> null
        }
        lines?.put(ScreenOcrDiagnostics.text(line.text, rect)
          .put("confidence", if (confidence.isFinite()) confidence.toDouble() else JSONObject.NULL)
          .put("state", reason ?: "candidate"))
        if (reason != null || filtered == null) null else {
          checkLearning(filtered.text,confidence)
          OcrLine(filtered.text, filtered.box, group)
        }
      }
    }
    diagnostic?.put("raw",raw)
    if (chat != null) {
      chat.addAll(candidates)
      return emptyList()
    }
    val grouped = SmartOcr.group(candidates, rejected?.let { rows ->
      { line, reason -> rows.put(ScreenOcrDiagnostics.text(line.text, line.rect).put("state", reason)); Unit }
    })
    diagnostic?.put("raw", raw)?.put("rejected", rejected)
    return grouped
  }

  private fun rememberDetections(sources: List<String>, start: Long) {
    // Count RAM reuse once per new visible source, not cache probes from render ticks.
    val keys = sources.mapTo(HashSet(), ::memoryText)
    if (keys == observations) return
    session.event("SOURCES",effectiveMode.ordinal,keys.size,keys.count { it !in observations },observations.count { it !in keys })
    val ctx=smartCacheContext()
    observations.retainAll(keys)
    visibleTickets.keys.retainAll(keys)
    for (source in sources) {
      val key=memoryText(source)
      if (!observations.add(key)) continue
      if (if (smartMode) smartCache.lookup(ctx,source)!=null else (key in cache || source in cache)) session.ramHit()
    }
    detectedAt.keys.retainAll(keys)
    for (key in keys) detectedAt.putIfAbsent(key, start)
  }

  private fun rejectPlate(text: String, rect: FrameRect, frame: OcrFrame, region: FrameRect? = null): Boolean {
    if (!VehiclePlate.candidate(text)) return false
    val drop = VehiclePlate.reject(text,rect,frame,region)
    if (drop) session.plate() else session.event("PLATE_PASS")
    return drop
  }

  private fun readLine(line: Text.Line, rect: FrameRect, crop: FrameRect, width: Int, height: Int): RemoteDialogue.Line? {
    if (LiveReading.navigation(line.text,RemoteDialogue.project(rect,crop))) {
      session.event("HUD_DISTANCE")
      return null
    }
    val original = RemoteDialogue.Line(line.text,rect,line.confidence)
    val result = RemoteDialogue.withoutPrompt(original,crop) {
      line.elements.mapNotNull { element ->
        val b = element.boundingBox ?: return@mapNotNull null
        RemoteDialogue.Line(element.text,FrameRect(b.left.toDouble()/width,b.top.toDouble()/height,
          b.width().toDouble()/width,b.height().toDouble()/height),line.confidence)
      }
    }
    if (result !== original) session.event("HUD_DROP",if (result == null) 1 else 0)
    return result
  }

  private fun subtitleText(result: Text, frame: OcrFrame, now: Long): SubtitleRead? {
    val width=frame.width
    val height=frame.height
    val crop=options.region.let { FrameRect(it.x,it.y,it.width,it.height) }
    val lines = result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
      val b = line.boundingBox ?: return@mapNotNull null
      val raw = FrameRect(b.left.toDouble()/width,b.top.toDouble()/height,
        b.width().toDouble()/width,b.height().toDouble()/height)
      if (RemoteDialogue.phoneHint(line.text,RemoteDialogue.project(raw,crop))) checkHandset = true
      if (b.height() < 7) return@mapNotNull null
      val read = readLine(line,raw,crop,width,height) ?: return@mapNotNull null
      if ((b.height() < height/30 || (line.confidence>0 && line.confidence<minConfidence)) &&
          !RemoteDialogue.firstRead(read,height)) {
        session.event("CUE_WEAK",b.height(),(line.confidence*100).toInt())
        return@mapNotNull null
      }
      val text = cleanOcr(read.text)
      val box = read.box
      if (text.length !in 2..160 || text.count(Char::isLetter)<2 || rejectPlate(text,box,frame,crop))
        return@mapNotNull null
      // Damaged prompts can lose every recognisable letter. Do not centre an
      // isolated right-corner fragment as dialogue even at high confidence.
      val video = RemoteDialogue.project(box,crop)
      if (video.cy>.76 && video.cx>.83 && video.w<.24 && box.cx>.75) {
        session.event("HUD_EDGE")
        return@mapNotNull null
      }
      if (!(line.confidence>=.8f && text.count(Char::isLetter)>=4) &&
        hud.isStatic(text,box.cx.toFloat(),box.cy.toFloat(),now)) return@mapNotNull null
      checkLearning(text,line.confidence)
      read.copy(text=text)
    }
    val included = RemoteDialogue.select(lines)
    if (included.isEmpty()) return null
    val raw = cleanOcr(included.joinToString("\n") { it.text }).take(420)
    val source = captionRead.caption(frame,included.map { it.box }.reduce(FrameRect::union),raw,now,options.ttlMs)
    if (source!=raw) session.event("CUE_HOLD",raw.length,source.length)
    val reliable = RemoteDialogue.accept(included,height)
    return SubtitleRead(if (smartMode && glossary.split(source).none { it.protected }) dialogue.read(source, now) else source, reliable)
  }

  private fun rememberRows(boxes: List<OverlayBox>, source: (Long) -> String?) {
    val fresh = boxes.mapNotNull { box ->
      if (previousOverlay.any { it.id == box.id && it.text == box.text }) null
      else source(box.id)?.let { traceDelivery(it,box.id); it to box.text }
    }
    if (fresh.isNotEmpty()) RecentTranslations.record(context.noBackupFilesDir, fresh)
  }

  private fun reconcile() {
    handler.removeCallbacks(tick)
    if (closed) return
    val revision = archive.revision.get()
    if (archiveRevision != revision) {
      archiveRevision = revision
      translationEpoch++
      cache.clear()
      smartCache.clear()
      if (phoneMode || fallbackPanel!=null) {
        phone.clearTranslations()
        smartPhone.clearTranslations()
      }
      retries.clear()
      failed.clear()
      unresolved.clear()
      inFlight.clear()
    }
    val now = SystemClock.elapsedRealtime()
    if (fullScreen) fallbackPanel?.let { reconcileScreenChat(now,it); return }
    if (smartMode) {
      when {
        phoneMode -> reconcilePhoneSmart(now)
        fullScreen -> reconcileFullscreenSmart(now)
        else -> reconcileSubtitleSmart(now)
      }
      return
    }
    if (phoneMode) { reconcilePhone(now); return }
    if (fullScreen) {
      val active = overlay.alive(now, screenTtl)
      requestTranslations(active.filter(overlay::seenInLatestFrame).map { it.text to it.normalized }, now)
      val live = active.mapNotNull { item ->
        val text = cache[item.normalized] ?: return@mapNotNull null
        val wasVisible = previousOverlay.any { it.id == item.id && it.text == text }
        if (!wasVisible && !overlay.seenInLatestFrame(item)) return@mapNotNull null
        OverlayBox(item.id, text, item.rect, item.seenAt + screenTtl - now)
      }
      val inputs = live.map { it.copy(ttlMs = 0) }.sortedBy { it.id }
      if (inputs != lastLayoutInputs) {
        lastLayoutInputs = inputs
        lastLayout = TvOverlayLayout.arrange(inputs, retainUnplaced = true)
      }
      val boxes = lastLayout.map { placed -> placed.copy(ttlMs = live.first { it.id == placed.id }.ttlMs) }
      val changed = boxes.map { it.copy(ttlMs = 0) } != previousOverlay.map { it.copy(ttlMs = 0) }
      if (changed || (boxes.isNotEmpty() && now >= tvOverlayExpires - maxOf(200, scanInterval + 50) &&
        live.minOf { it.ttlMs } + now > tvOverlayExpires)) {
        val sentAt = System.nanoTime()
        val clients = ServerController.core.sendOverlay(OverlayMessage(videoWidth, videoHeight, boxes))
        session.event(if (changed) "TV_OVERLAY" else "TV_LEASE",clients,boxes.size,if(changed) 1 else 0)
        if (changed) rememberRows(boxes) { id -> active.firstOrNull { it.id == id }?.text }
        if (ScreenOcrDiagnostics.enabled) ScreenOcrDiagnostics.published(boxes, clients)
        TranslationMetrics.record("websocket", sentAt)
        if (clients > 0 && boxes.isNotEmpty()) {
          val fresh = boxes.filter { box -> previousOverlay.none { it.id == box.id && it.text == box.text } }.map { it.id }.toSet()
          active.filter { it.id in fresh }.forEach {
            detectedAt[it.normalized]?.let { start -> TranslationMetrics.record("ocrToWebSocket", start) }
          }
          update { state -> state.copy(turkish = boxes.joinToString(" · ") { it.text }.take(420)) }
        }
        previousOverlay = boxes
        tvOverlayExpires = now + (boxes.minOfOrNull { it.ttlMs } ?: 0)
      }
      active.minOfOrNull { it.seenAt + screenTtl }?.let { scheduleAt(it, now) }
      return
    }
    tracker.expire(now, options.ttlMs)
    val source = tracker.text
    val requested = tracker.translationSource(now, options.ttlMs)
    val pinned = caption?.takeIf { it.source == source }
    if (requested.isNotEmpty() && requested != pinned?.source) requestTranslations(listOf(requested to requested), now)
    val translated = pinned?.text ?: if (tracker.readyForPublication(now, options.ttlMs)) cache[source] else null
    val previous = caption
    val shown = delivery.select(previous, source, translated, tracker.seenAt,
      now, options.ttlMs, options.minimumMs) { cache[it] }
    caption = shown
    if (shown == null) {
      if (previous != null) {
        captionLease.clear()
        ServerController.core.clearIfCurrent(previous.text)
        session.event("TV_CLEAR")
        update { it.copy(turkish = "", english = source) }
      }
    } else if (captionLease.due(shown, now)) publishCaption(shown, now)
    listOfNotNull(shown?.until, (tracker.seenAt + options.ttlMs).takeIf { source.isNotEmpty() })
      .minOrNull()?.let { scheduleAt(it, now) }
  }

  private fun reconcilePhone(now: Long) {
    phone.applyTranslations(cache::get)
    val visible = phone.visible()
    requestTranslations(visible.filter { it.translated == null }.map { it.source to it.key }, now)
    val inputs = visible.mapNotNull { item -> item.translated?.let { OverlayBox(item.id, it, item.rect, 0) } }
    val changed = inputs != lastLayoutInputs
    if (changed) {
      lastLayoutInputs = inputs
      lastLayout = phoneLayout.arrangeAnchored(inputs)
    }
    if (changed || (lastLayout.isNotEmpty() && now >= tvOverlayExpires)) {
      val started = System.nanoTime()
      val boxes = lastLayout.map { it.copy(ttlMs = PhoneScreen.LEASE_MS) }
      val clients = ServerController.core.sendOverlay(OverlayMessage(videoWidth, videoHeight, boxes))
      session.event(if (changed) "TV_OVERLAY" else "TV_LEASE",clients,boxes.size,if(changed) 1 else 0)
      TranslationMetrics.record("websocket", started)
      if (changed) {
        if (clients > 0) visible.filter { item ->
          item.translated != null && previousOverlay.none { it.id == item.id && it.text == item.translated }
        }.forEach { item -> detectedAt[item.key]?.let { TranslationMetrics.record("phoneToWebSocket", it) } }
        update { state -> state.copy(turkish = boxes.joinToString(" · ") { it.text }.take(420)) }
        previousOverlay = boxes
      }
      tvOverlayExpires = now + PhoneScreen.RENEW_AFTER_MS
    }
    if (lastLayout.isNotEmpty()) scheduleAt(tvOverlayExpires, now)
  }

  private fun reconcilePhoneSmart(now: Long) {
    val ctx = smartCacheContext()
    smartPhone.applyCachedTranslations { smartCache.lookup(ctx, it) }
    val visible = smartPhone.visible()
    requestTranslationsSmart(smartPhone.translationRequests(), now)
    val inputs = gta.screen?.let { panel ->
      reading.place(panel,visible.map { OverlayBox(it.id+1000000L,it.translated.orEmpty(),it.rect,0,it.bubble) },now)
    } ?: visible.mapNotNull { item ->
      item.translated?.let { OverlayBox(item.id + 1000000L, it, gta.sideAnchor(item.rect), 0, item.bubble) }
    }
    val changed = inputs != lastLayoutInputs || (inputs.isEmpty() && previousOverlay.isNotEmpty())
    if (changed) {
      lastLayoutInputs = inputs
      val chatIds = visible.filter { it.bubble != null }.mapTo(hashSetOf()) { it.id + 1000000L }
      lastLayout = if (gta.screen != null) inputs.sortedBy { it.id }.map(ScreenChat::readable) else phoneLayout.arrangeAnchored(inputs, chatIds)
    }
    if (changed || (lastLayout.isNotEmpty() && now >= tvOverlayExpires)) {
      val started = System.nanoTime()
      val boxes = lastLayout.map { it.copy(ttlMs = PhoneScreen.LEASE_MS) }
      val clients = ServerController.core.sendOverlay(OverlayMessage(videoWidth, videoHeight, boxes, phone = true))
      session.event(if (changed) "TV_OVERLAY" else "TV_LEASE",clients,boxes.size,if(changed) 1 else 0)
      TranslationMetrics.record("websocket", started)
      if (changed) {
        rememberRows(boxes) { id -> visible.firstOrNull { it.id + 1000000L == id }?.source }
        if (clients > 0) visible.filter { item ->
          item.translated != null && previousOverlay.none { it.id == item.id + 1000000L && it.text == item.translated }
        }.forEach { item -> detectedAt[memoryText(item.source)]?.let { TranslationMetrics.record("phoneToWebSocket", it) } }
        if (previousOverlay.map { it.text } != boxes.map { it.text }) {
          update { state -> state.copy(turkish = boxes.joinToString(" · ") { it.text }.take(420)) }
        }
        previousOverlay = boxes
      }
      tvOverlayExpires = now + PhoneScreen.RENEW_AFTER_MS
    }
    if (lastLayout.isNotEmpty()) scheduleAt(tvOverlayExpires, now)
  }

  /** Tizen 3.3.2 treats all rows of a phone message as chat. Use its native
   * side column for pure chat and pre-anchor chat alone in a mixed HUD scene. */
  private fun reconcileScreenChat(now: Long, panel: FrameRect) {
    val ctx = smartCacheContext()
    val smart = smartMode
    smartPhone.applyCachedTranslations { if (smart) smartCache.lookup(ctx,it) else cache[memoryText(it)] }
    val visible = smartPhone.visible()
    val req = smartPhone.translationRequests().map { if(smart) it else it.first to memoryText(it.first) }
    val external = if (smart) smartOverlay.alive(now,screenTtl).filter(smartOverlay::seenInLatestFrame)
      .map { it.text to (it.id to it.rect) }
    else overlay.alive(now,screenTtl).filter(overlay::seenInLatestFrame).map { it.text to (it.id to it.rect) }
    val others = external.filter { it.second.second.overlap(panel)<.10 }
    val all = req + others.map { it.first to if (smart) SmartTextMatcher.canonicalKey(it.first) else memoryText(it.first) }
    if (smart) requestTranslationsSmart(all,now) else requestTranslations(all,now)
    val normal = others.mapNotNull { (source,item) ->
      val tr=if(smart) smartCache.lookup(ctx,source) else cache[memoryText(source)]
      tr?.let { OverlayBox(item.first,it,item.second,0) }
    }
    val pure=normal.isEmpty()
    val rows=reading.place(panel,visible.map {
      OverlayBox(it.id+1000000L,it.translated.orEmpty(),it.rect,0,it.bubble)
    },now)
    val inputs=(rows+normal).sortedBy { it.id }
    val changed=inputs!=lastLayoutInputs ||
      (inputs.isEmpty() && previousOverlay.isNotEmpty())
    if (changed) {
      lastLayoutInputs=inputs
      val chat = if (pure) rows.map(ScreenChat::readable) else {
        val column = rows.firstOrNull()?.rect?.let { FrameRect(it.x,0.0,it.w,1.0) } ?: panel
        ScreenChat.mixed(column,rows)
      }
      lastLayout=chat + TvOverlayLayout.arrange(normal,retainUnplaced=true).map { placed ->
        if (placed.rect.overlap(panel)>.05) normal.first { it.id==placed.id } else placed
      }
    }
    if (changed || (inputs.isNotEmpty() && now >= tvOverlayExpires)) {
      val boxes=lastLayout.map { it.copy(ttlMs=if(pure) PhoneScreen.LEASE_MS else screenTtl) }
      val clients=ServerController.core.sendOverlay(OverlayMessage(videoWidth,videoHeight,boxes,phone=pure))
      session.event(if (changed) "TV_SCREEN_CHAT" else "TV_LEASE",clients,rows.size,normal.size,if(changed) 1 else 0)
      if (changed) {
        rememberRows(boxes) { id -> visible.firstOrNull { it.id+1000000L==id }?.source
          ?: others.firstOrNull { it.second.first==id }?.first }
        previousOverlay=boxes
        update { state -> state.copy(turkish=boxes.joinToString(" · ") { it.text }.take(420)) }
      }
      tvOverlayExpires=now+if(pure) PhoneScreen.RENEW_AFTER_MS else maxOf(100L,screenTtl-scanInterval)
    }
    if (inputs.isNotEmpty()) scheduleAt(tvOverlayExpires,now)
  }

  private fun reconcileFullscreenSmart(now: Long) {
    val ctx = smartCacheContext()
    val active = smartOverlay.alive(now, screenTtl)
    requestTranslationsSmart(active.filter(smartOverlay::seenInLatestFrame).map { it.text to it.canonicalKey }, now)
    val live = active.mapNotNull { item ->
      val text = smartCache.lookup(ctx, item.text) ?: return@mapNotNull null
      val wasVisible = previousOverlay.any { it.id == item.id && it.text == text }
      if (!wasVisible && !smartOverlay.seenInLatestFrame(item)) return@mapNotNull null
      OverlayBox(item.id, text, item.rect, item.seenAt + screenTtl - now)
    }
    val inputs = live.map { it.copy(ttlMs = 0) }.sortedBy { it.id }
    if (inputs != lastLayoutInputs) {
      lastLayoutInputs = inputs
      lastLayout = TvOverlayLayout.arrange(inputs, retainUnplaced = true)
    }
    val boxes = lastLayout.map { placed -> placed.copy(ttlMs = live.first { it.id == placed.id }.ttlMs) }
    val changed = boxes.map { it.copy(ttlMs = 0) } != previousOverlay.map { it.copy(ttlMs = 0) }
    if (changed || (boxes.isNotEmpty() && now >= tvOverlayExpires - maxOf(200, scanInterval + 50) &&
        live.minOf { it.ttlMs } + now > tvOverlayExpires)) {
      val sentAt = System.nanoTime()
      val clients = ServerController.core.sendOverlay(OverlayMessage(videoWidth, videoHeight, boxes))
      session.event(if (changed) "TV_OVERLAY" else "TV_LEASE",clients,boxes.size,if(changed) 1 else 0)
      if (changed) rememberRows(boxes) { id -> active.firstOrNull { it.id == id }?.text }
      if (ScreenOcrDiagnostics.enabled) ScreenOcrDiagnostics.published(boxes, clients)
      TranslationMetrics.record("websocket", sentAt)
      if (clients > 0 && boxes.isNotEmpty()) {
        val fresh = boxes.filter { box -> previousOverlay.none { it.id == box.id && it.text == box.text } }.map { it.id }.toSet()
        active.filter { it.id in fresh }.forEach {
          detectedAt[memoryText(it.text)]?.let { start -> TranslationMetrics.record("ocrToWebSocket", start) }
        }
        update { state -> state.copy(turkish = boxes.joinToString(" · ") { it.text }.take(420)) }
      }
      previousOverlay = boxes
      tvOverlayExpires = now + (boxes.minOfOrNull { it.ttlMs } ?: 0)
    }
    active.minOfOrNull { it.seenAt + screenTtl }?.let { scheduleAt(it, now) }
  }

  private fun reconcileSubtitleSmart(now: Long) {
    val ctx = smartCacheContext()
    smartTracker.expire(now, options.ttlMs)
    val source = smartTracker.text
    val requested = smartTracker.translationSource(now, options.ttlMs)
    val pinned = caption?.takeIf { it.source == source }
    if (requested.isNotEmpty() && requested != pinned?.source) {
      requestTranslationsSmart(listOf(requested to SmartTextMatcher.canonicalKey(requested)), now)
    }
    val translated = pinned?.text ?: if (smartTracker.readyForPublication(now, options.ttlMs)) smartCache.lookup(ctx, source) else null
    val previous = caption
    val shown = delivery.select(previous, source, translated, smartTracker.seenAt,
      now, options.ttlMs, options.minimumMs) { smartCache.lookup(ctx,it) }
    caption = shown
    if (shown == null) {
      if (previous != null) {
        captionLease.clear()
        ServerController.core.clearIfCurrent(previous.text)
        session.event("TV_CLEAR")
        update { it.copy(turkish = "", english = source) }
      }
    } else if (captionLease.due(shown, now)) publishCaption(shown, now)
    listOfNotNull(shown?.until, (smartTracker.seenAt + options.ttlMs).takeIf { source.isNotEmpty() })
      .minOrNull()?.let { scheduleAt(it, now) }
  }

  private fun requestTranslationsSmart(sources: List<Pair<String, String>>, now: Long) {
    val activeKeys = sources.mapTo(hashSetOf()) { it.second }
    retries.retain(activeKeys)
    unresolved.retainAll(activeKeys)
    retries.next(now)?.let { scheduleAt(it, now) }
    failed.entries.removeAll { now >= it.value }
    failed.values.minOrNull()?.let { scheduleAt(it, now) }
    if (sources.isEmpty()) return
    val ctx = smartCacheContext()
    val unique = sources.filter { it.second.isNotEmpty() }.distinctBy { it.second }
    val started = System.nanoTime()
    val misses = unique.filter { (source, _) -> smartCache.lookup(ctx, source) == null }
    TranslationMetrics.record("ram", started)
    val pending = misses.filter { (_, dedupKey) -> dedupKey !in inFlight && dedupKey !in unresolved && dedupKey !in failed && !retries.blocked(dedupKey, now) }
    if (pending.size > inFlight.room) {
      inFlight.releaseObsolete(unique.mapTo(HashSet()) { it.second }, minOf(inFlight.limit, pending.size))
    }
    for ((source, dedupKey) in pending.take(inFlight.room)) {
      val normalizedForArchive = memoryText(source)
      val key = ArchiveKey(options.archive.gameId, source, normalizedForArchive, options.engineKey, archiveVersion(source))
      val requestId = ++ticket
      bindTicket(source,requestId)
      val epoch = translationEpoch
      val attempt = inFlight.start(dedupKey)
      val retry = retries.isRetry(dedupKey)
      attempt.ticket = requestId
      attempt.onSend = {
        session.request(retry,requestId)
        session.event("HTTP_CHARS",requestId,attempt.characters)
      }
      attempt.onCancel = { session.event("CANCEL",requestId,if(attempt.sent) 1 else 0) }
      var lookupSettled = false
      fun continueWith(archived: LocalResult?, error: Boolean = false) {
        if (lookupSettled || closed || epoch != translationEpoch || !inFlight.current(dedupKey, attempt)) return
        lookupSettled = true
        if (archived != null) {
          if (archived.learned) session.learnedHit() else session.hit()
          inFlight.finish(dedupKey, attempt)
          smartCache.put(ctx, source, archived.text)
          reconcile()
          return
        }
        val stillVisible = when (effectiveMode) {
          TranslationMode.PHONE -> smartPhone.visible().any { it.canonicalKey == dedupKey && it.translated == null }
          TranslationMode.FULLSCREEN -> (fallbackPanel!=null && smartPhone.translationRequests().any { it.second==dedupKey }) ||
            smartOverlay.alive(SystemClock.elapsedRealtime(), screenTtl)
            .any { smartOverlay.seenInLatestFrame(it) && it.canonicalKey == dedupKey }
          TranslationMode.SUBTITLE -> {
            val activeSrc = smartTracker.translationSource(SystemClock.elapsedRealtime(), options.ttlMs)
            activeSrc.isNotEmpty() && SmartTextMatcher.canonicalKey(activeSrc) == dedupKey
          }
        }
        if (options.packageMode && (packageOnly || error)) {
          localMiss(dedupKey, attempt, error)
          return
        }
        if (!modelReady || !stillVisible) {
          inFlight.finish(dedupKey, attempt)
          if (!modelReady) failed[dedupKey] = SystemClock.elapsedRealtime() + 1000
          return
        }
        translateLiveSmart(key, dedupKey, ctx, epoch, attempt)
      }
      val deadline = Runnable { continueWith(null) }
      if (options.engine == EngineId.OFFLINE) handler.postDelayed(deadline, 28)
      archive.lookups.execute {
        if (attempt.cancelled) return@execute
        val lookupStarted = System.nanoTime()
        val result = runCatching { lookupDialogue(key, requestId) }
          .onFailure { session.event("SQL_ERROR",requestId) }
        TranslationMetrics.record("sqlite", lookupStarted)
        handler.post {
          handler.removeCallbacks(deadline)
          continueWith(result.getOrNull(),result.isFailure)
        }
      }
    }
  }

  private fun translateLiveSmart(
    key: ArchiveKey,
    dedupKey: String,
    ctx: TranslationCacheContext,
    epoch: Long,
    attempt: TranslationAttempt,
  ) {
    val started = System.nanoTime()
    val isCloud = options.cloudEnabled
    attempt.canRelease = isCloud
    update { it.copy(translation = "Çevriliyor") }
    provider.translate(TranslationRequest(key.source, glossary, attempt = attempt)).addOnCompleteListener(callbackExecutor) { task ->
      TranslationMetrics.record(if (isCloud) "googlePipeline" else "mlkit", started)
      if (closed || epoch != translationEpoch || !inFlight.current(dedupKey, attempt)) return@addOnCompleteListener
      inFlight.finish(dedupKey, attempt)
      val text = if (task.isSuccessful) task.result.trim().take(1200).takeIf { TranslationQuality.usable(key.source, it, glossary) }.orEmpty() else ""
      if (text.isBlank()) session.event("NO_RESULT",attempt.ticket)
      if (text.isBlank()) retries.fail(dedupKey, SystemClock.elapsedRealtime(), isCloud)
      else smartCache.put(ctx, key.source, text)
      update { it.copy(translation = if (inFlight.busy) "Çevriliyor" else if (text.isNotEmpty()) engineReady()
        else if (options.cloudEnabled) task.exception?.message?.take(180) ?: "Google Cloud çevirisi tamamlanamadı."
        else "Çeviri tamamlanamadı") }
      if (isCloud && attempt.sent && text.isNotEmpty()) learn(key.source, text, attempt.ticket)
      reconcile()
      // Personal archive data remains untouched by Remote Play GTA sessions.
    }
  }

  private fun publishCaption(shown: SubtitleCaption, now: Long) {
    if (shown.sentAt == 0L) RecentTranslations.record(context.noBackupFilesDir, listOf(shown.source to shown.text))
    val started = System.nanoTime()
    val result = captionLease.publish(ServerController.core, shown, now, options.intervalMs)
    if (result == null) session.event("TV_CAPTION_LEASE")
    else {
      session.event("TV_CAPTION",result.clients,result.status.ordinal)
      traceDelivery(shown.source,0L)
      if (result.status == SendStatus.SENT) {
        detectedAt[memoryText(shown.source)]?.let {
          TranslationMetrics.record("ocrToWebSocket", it)
          TranslationMetrics.record(if (options.cloudEnabled) "cloudSubtitleTotal" else "localSubtitleTotal", it)
        }
        update { it.copy(turkish = shown.text) }
      }
    }
    TranslationMetrics.record("websocket", started)
    shown.sentAt = now
  }

  private fun requestTranslations(sources: List<Pair<String, String>>, now: Long) {
    val activeKeys = sources.mapTo(hashSetOf()) { it.second }
    retries.retain(activeKeys)
    unresolved.retainAll(activeKeys)
    retries.next(now)?.let { scheduleAt(it, now) }
    failed.entries.removeAll { now >= it.value }
    failed.values.minOrNull()?.let { scheduleAt(it, now) }
    if (sources.isEmpty()) return
    val unique = sources.distinctBy { it.second }
    val started = System.nanoTime()
    val misses = unique.filter { (_, normalized) -> normalized !in cache }
    TranslationMetrics.record("ram", started)
    val pending = misses.filter { (_, normalized) -> normalized !in inFlight && normalized !in unresolved && normalized !in failed && !retries.blocked(normalized, now) }
    if (pending.size > inFlight.room) {
      inFlight.releaseObsolete(sources.mapTo(HashSet()) { it.second }, minOf(2, pending.size))
    }
    for ((source, normalized) in pending.take(inFlight.room)) {
      val key = ArchiveKey(options.archive.gameId, source, normalized, options.engineKey, archiveVersion(source))
      val requestId = ++ticket
      bindTicket(source,requestId)
      val epoch = translationEpoch
      val attempt = inFlight.start(normalized)
      val retry = retries.isRetry(normalized)
      attempt.ticket = requestId
      attempt.onSend = {
        session.request(retry,requestId)
        session.event("HTTP_CHARS",requestId,attempt.characters)
      }
      attempt.onCancel = { session.event("CANCEL",requestId,if(attempt.sent) 1 else 0) }
      var lookupSettled = false
      fun continueWith(archived: LocalResult?, error: Boolean = false) {
        if (lookupSettled || closed || epoch != translationEpoch || !inFlight.current(normalized, attempt)) return
        lookupSettled = true
        if (archived != null) {
          if (archived.learned) session.learnedHit() else session.hit()
          inFlight.finish(normalized, attempt)
          cache[normalized] = archived.text
          reconcile()
          return
        }
        val stillVisible = when (effectiveMode) {
          TranslationMode.PHONE -> phone.visible().any { it.key == normalized && it.translated == null }
          TranslationMode.FULLSCREEN -> (fallbackPanel!=null && smartPhone.translationRequests().any { memoryText(it.first)==normalized }) ||
            overlay.alive(SystemClock.elapsedRealtime(), screenTtl)
            .any { overlay.seenInLatestFrame(it) && it.normalized == normalized }
          TranslationMode.SUBTITLE -> tracker.translationSource(SystemClock.elapsedRealtime(), options.ttlMs) == normalized
        }
        if (options.packageMode && (packageOnly || error)) {
          localMiss(normalized, attempt, error)
          return
        }
        if (!modelReady || !stillVisible) {
          inFlight.finish(normalized, attempt)
          if (!modelReady) failed[normalized] = SystemClock.elapsedRealtime() + 1000
          return
        }
        translateLive(key, epoch, attempt)
      }
      val deadline = Runnable { continueWith(null) }
      // Package mode waits only for its local lookup. Never treat a broken database as a miss.
      if (options.engine == EngineId.OFFLINE) handler.postDelayed(deadline, 28)
      archive.lookups.execute {
        if (attempt.cancelled) return@execute
        val lookupStarted = System.nanoTime()
        val result = runCatching { lookupDialogue(key, requestId) }
          .onFailure { session.event("SQL_ERROR",requestId) }
        TranslationMetrics.record("sqlite", lookupStarted)
        handler.post {
          handler.removeCallbacks(deadline)
          continueWith(result.getOrNull(),result.isFailure)
        }
      }
    }
  }

  private fun translateLive(key: ArchiveKey, epoch: Long, attempt: TranslationAttempt) {
    val started = System.nanoTime()
    val isCloud = options.cloudEnabled
    attempt.canRelease = isCloud
    update { it.copy(translation = "Çevriliyor") }
    provider.translate(TranslationRequest(key.source, glossary, attempt = attempt)).addOnCompleteListener(callbackExecutor) { task ->
      TranslationMetrics.record(if (isCloud) "googlePipeline" else "mlkit", started)
      if (closed || epoch != translationEpoch || !inFlight.current(key.normalized, attempt)) return@addOnCompleteListener
      inFlight.finish(key.normalized, attempt)
      val text = if (task.isSuccessful) task.result.trim().take(1200).takeIf { TranslationQuality.usable(key.source, it, glossary) }.orEmpty() else ""
      if (text.isBlank()) session.event("NO_RESULT",attempt.ticket)
      if (text.isBlank()) retries.fail(key.normalized, SystemClock.elapsedRealtime(), isCloud)
      else cache[key.normalized] = text
      update { it.copy(translation = if (inFlight.busy) "Çevriliyor" else if (text.isNotEmpty()) engineReady()
        else if (options.cloudEnabled) task.exception?.message?.take(180) ?: "Google Cloud çevirisi tamamlanamadı."
        else "Çeviri tamamlanamadı") }
      if (isCloud && attempt.sent && text.isNotEmpty()) learn(key.source, text, attempt.ticket)
      reconcile()
      // Personal archive data remains untouched by Remote Play GTA sessions.
    }
  }

  private fun scheduleAt(time: Long, now: Long) { handler.postDelayed(tick, maxOf(1, time - now)) }

  fun resetStream() {
    lastHint = null
    gta.reset()
    resetRecognition()
  }

  private fun resetRecognition() {
    scanEpoch++
    checkHandset = false
    manual.clear()
    delivery.clear()
    reading.clear()
    chatRead.clear()
    captionRead.clear()
    screenRead.clear()
    nextSearch = 0L
    cropEvidence = false
    fallbackPanel = null
    fallbackSeen = 0L
    observations.clear()
    visibleTickets.clear()
    lowConfidence.clear()
    retries.clear()
    dialogue = expo.modules.ps5translator.core.DialogueWindow()
    lastChatSources = null
    nextPhoneAudit = 0L
    lastScanAt = 0L
    handler.removeCallbacks(tick)
    inFlight.clear()
    tracker = SubtitleTracker(options.intervalMs, options.confirmations)
    smartTracker = SmartSubtitleTracker(options.intervalMs, options.confirmations)
    overlay.clear()
    smartOverlay.clear()
    phone.clear()
    smartPhone.clear()
    phoneLayout.clear()
    hud.clear()
    caption?.let { ServerController.core.clearIfCurrent(it.text); session.event("TV_CLEAR") }
    caption = null
    captionLease.clear()
    if (previousOverlay.isNotEmpty()) {
      val clients = ServerController.core.sendOverlay(OverlayMessage(videoWidth, videoHeight, emptyList()))
      session.event("TV_CLEAR_ROWS",clients,previousOverlay.size)
    }
    previousOverlay = emptyList()
    lastLayoutInputs = emptyList()
    lastLayout = emptyList()
    lastScene = null
    detectedAt.clear()
    tvOverlayExpires = 0
  }

  fun close() {
    closed = true
    resetStream()
    ocrWorker.execute { recognizer.close() }
    ocrWorker.shutdown()
    provider.close()
  }
}

internal fun GtaPhoneGate.resolveMode(selected: TranslationMode): TranslationMode =
  if (screen != null) TranslationMode.PHONE else selected

private class HudFilter {
  private data class Seen(val x: Float, val y: Float, val start: Long, val last: Long)
  private val samples = LinkedHashMap<String, Seen>()
  fun isStatic(text: String, x: Float, y: Float, now: Long): Boolean {
    if (x in .29f.. .71f) return false
    samples.entries.removeAll { now - it.value.last > 4800 }
    val previous = samples[text]
    val stable = previous != null && kotlin.math.abs(previous.x - x) < .025 && kotlin.math.abs(previous.y - y) < .045
    val start = if (stable) previous!!.start else now
    samples[text] = Seen(x, y, start, now)
    if (samples.size > 64) samples.remove(samples.keys.first())
    return now - start >= 5800
  }
  fun clear() = samples.clear()
}
