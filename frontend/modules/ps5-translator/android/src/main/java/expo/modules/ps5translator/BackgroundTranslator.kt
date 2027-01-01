package expo.modules.ps5translator

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import expo.modules.ps5translator.core.TranslationAttempt
import expo.modules.ps5translator.core.SmartTextMatcher
import android.os.Handler
import android.os.Looper
import android.util.Log
import expo.modules.ps5translator.core.GameGlossary
import expo.modules.ps5translator.core.TranslationQuality
import expo.modules.ps5translator.core.TranslationRetries
import expo.modules.ps5translator.core.DetectedText
import expo.modules.ps5translator.core.FrameRect
import expo.modules.ps5translator.core.SmartPhoneTracker
import expo.modules.ps5translator.core.SmartTranslationCache
import expo.modules.ps5translator.core.TranslationCacheContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal object BackgroundTranslator {
  private val executor = Executors.newSingleThreadExecutor()
  private val busy = AtomicBoolean(false)
  private val systemEpoch = AtomicLong(0L)
  @Volatile var enabled = false
  @Volatile var smartMode = false
    private set
  @Volatile var status = "idle"
  @Volatile var lastEnglish = ""
  @Volatile var lastTurkish = ""
  @Volatile private var lastProcessed = 0L
  @Volatile private var lastDetected = 0L
  private var provider: TranslationProvider? = null
  private var glossary = GameGlossary(emptyList())
  private val retries = TranslationRetries()
  private val pending = mutableSetOf<String>()
  private var cloud = false
  private var lastFrame: String? = null
  private var lastOcr = emptyList<android.os.Bundle>()
  private var lastOcrAt = 0L
  private var emptyReads = 0
  private val main = Handler(Looper.getMainLooper())
  private var refresh: Runnable? = null
  @Volatile private var ready = false
  private val cache = object : LinkedHashMap<String, String>(128, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 150
  }
  private val smartTracker = SmartPhoneTracker(maxMessages = 24, maxMissedScans = 2, missGraceMs = 2400L)
  private val smartCache = SmartTranslationCache(maxEntries = 384, maxTotalChars = 120_000)
  private var smartContext = TranslationCacheContext(sourceLang = "en", targetLang = "tr", engine = "offline", gameId = "screen")
  private var activeOverlays: List<Pair<String, FrameRect>> = emptyList()

  fun setSmartMode(enabledSmart: Boolean) {
    if (smartMode == enabledSmart) return
    smartMode = enabledSmart
    systemEpoch.incrementAndGet()
    executor.execute {
      lastFrame = null
      smartTracker.clear()
      activeOverlays = emptyList()
    }
  }

  fun start(context: Context, options: TranslationOptions) {
    systemEpoch.incrementAndGet()
    enabled = true
    ready = false
    smartMode = options.system == TranslationSystem.SMART
    status = "preparing"
    executor.execute {
      refresh?.let { main.removeCallbacks(it) }
      refresh = null
      emptyReads = 0
      lastFrame = null
      lastOcr = emptyList()
      provider?.close()
      val selected = if (options.packageMode) ScreenPackage(context,options)
        else options.engine.provider(context,options.cloudLimits)
      provider = selected
      glossary = GameGlossary(options.glossary)
      cloud = options.cloudEnabled
      smartContext = TranslationCacheContext(engine = options.engineKey, gameId = "screen")
      cache.clear()
      smartCache.clear()
      smartTracker.clear()
      activeOverlays = emptyList()
      pending.clear()
      retries.clear()
      selected.prepare().addOnCompleteListener(executor) { task ->
        if (!enabled || selected !== provider) return@addOnCompleteListener
        ready = task.isSuccessful
        if (ready) ScreenCaptureFrames.latest?.let { process(context, it, forced = true) }
        status = if (ready) "running" else "model_error: ${task.exception?.message}"
      }
    }
  }

  // Only a fresh OCR pass can place a completed result on screen.
  private fun request(context: Context, source: String, epoch: Long) {
    val now = android.os.SystemClock.elapsedRealtime()
    val key = if (provider is ScreenPackage) SmartTextMatcher.canonicalKey(source) else source
    if (pending.size >= 3 || retries.blocked(source, now) || !pending.add(key)) return
    val selected = checkNotNull(provider)
    selected.translate(TranslationRequest(source, glossary)).addOnCompleteListener(executor) { task ->
      if (selected !== provider || !enabled) return@addOnCompleteListener
      pending.remove(key)
      if (epoch != systemEpoch.get()) return@addOnCompleteListener
      val text = if (task.isSuccessful) task.result.trim() else ""
      if (TranslationQuality.usable(source, text, glossary)) {
        cache[source] = text
        smartCache.put(smartContext, source, text)
        status = "running"
      } else {
        retries.fail(source, android.os.SystemClock.elapsedRealtime(), cloud)
        status = "translation_error"
      }
      // MediaProjection may stop delivering frames on a still screen.
      refresh?.let { main.removeCallbacks(it) }
      val next = Runnable {
        if (enabled && epoch == systemEpoch.get()) {
          ScreenCaptureFrames.latest?.let { process(context, it, forced = true) }
        }
      }
      refresh = next
      val delay = if (text.isNotEmpty() && status == "running") 80L
        else retries.next(android.os.SystemClock.elapsedRealtime())?.let {
          (it - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(80L)
        } ?: 80L
      main.postDelayed(next, delay)
    }
  }

  fun stop(context: Context) {
    enabled = false
    ready = false
    status = "stopped"
    lastEnglish = ""
    lastTurkish = ""
    systemEpoch.incrementAndGet()
    executor.execute {
      refresh?.let { main.removeCallbacks(it) }
      refresh = null
      emptyReads = 0
      lastFrame = null
      lastOcr = emptyList()
      provider?.close()
      provider = null
      smartTracker.clear()
      activeOverlays = emptyList()
    }
    Handler(Looper.getMainLooper()).post { runCatching { TranslationOverlay.show(context, "") } }
  }

  fun process(context: Context, frame: String, forced: Boolean = false) {
    if (!enabled || !ready || !busy.compareAndSet(false, true)) return
    val now = android.os.SystemClock.elapsedRealtime()
    val minSpacing = 800L
    if (!forced && now - lastProcessed < minSpacing) {
      busy.set(false)
      return
    }
    lastProcessed = now
    val useSmart = smartMode
    val epoch = systemEpoch.get()
    executor.execute {
      try {
        if (!enabled || epoch != systemEpoch.get()) return@execute
        if (lastFrame != frame || lastOcr.isEmpty() || now - lastOcrAt >= 5000L) {
          lastOcr = ScreenTextRecognizer.recognize(frame, useSmart)
          lastFrame = frame
          lastOcrAt = now
        }
        if (ScreenCaptureFrames.latest != frame || epoch != systemEpoch.get()) return@execute
        if (lastOcr.isEmpty()) {
          if (++emptyReads <= 3) main.postDelayed({
            if (enabled && epoch == systemEpoch.get() && ScreenCaptureFrames.latest == frame) {
              process(context, frame, forced = true)
            }
          }, 950L)
        } else emptyReads = 0
        if (useSmart) processSmart(context, lastOcr, epoch)
        else processClassic(context, lastOcr, epoch)
      } catch (e: Exception) {
        status = "translation_error: ${e.message}"
        Log.e("BackgroundTranslator", "OCR/translation failed", e)
      } finally {
        busy.set(false)
        if (enabled && epoch == systemEpoch.get()) {
          ScreenCaptureFrames.latest?.takeIf { it != frame }?.let { process(context, it, forced = true) }
        }
      }
    }
  }

  private fun processClassic(context: Context, blocks: List<android.os.Bundle>, epoch: Long) {
    val detected = blocks.mapNotNull { block ->
      val source = block.getString("text")?.trim()?.replace("\n", " ") ?: ""
      if (source.length < 2 || !source.any(Char::isLetter)) null
      else source to block
    }.take(24)
    retries.retain(detected.mapTo(hashSetOf()) { it.first })
    if (detected.isEmpty()) {
      if (android.os.SystemClock.elapsedRealtime() - lastDetected > 2500) {
        lastEnglish = ""
        lastTurkish = ""
        Handler(Looper.getMainLooper()).post {
          if (!enabled || epoch != systemEpoch.get()) return@post
          runCatching { TranslationOverlay.showBlocks(context, emptyList()) }
        }
      }
      return
    }
    lastDetected = android.os.SystemClock.elapsedRealtime()
    val positioned = ArrayList<TranslationOverlay.Block>()
    for ((source, block) in detected) {
      if (!enabled || epoch != systemEpoch.get()) return
      val translated = cache[source] ?: smartCache.lookup(smartContext, source)
      if (translated == null) {
        request(context, source, epoch)
        continue
      }
      positioned.add(TranslationOverlay.Block(
        translated,
        block.getInt("left"), block.getInt("top"),
        block.getInt("right"), block.getInt("bottom"),
        block.getInt("frameWidth"), block.getInt("frameHeight")
      ))
    }
    if (!enabled || epoch != systemEpoch.get()) return
    lastEnglish = detected.joinToString("\n") { it.first }.take(600)
    lastTurkish = positioned.joinToString("\n") { it.text }.take(600)
    Handler(Looper.getMainLooper()).post {
      if (!enabled || epoch != systemEpoch.get()) return@post
      runCatching { TranslationOverlay.showBlocks(context, positioned) }
        .onFailure { status = "overlay_error: ${it.message}" }
    }
  }

  private fun processSmart(context: Context, rawBlocks: List<android.os.Bundle>, epoch: Long) {
    val now = android.os.SystemClock.elapsedRealtime()
    var frameW = 0
    var frameH = 0
    val detections = rawBlocks.mapNotNull { block ->
      val text = block.getString("text")?.trim() ?: return@mapNotNull null
      val fw = block.getInt("frameWidth")
      val fh = block.getInt("frameHeight")
      if (fw <= 0 || fh <= 0) return@mapNotNull null
      frameW = fw
      frameH = fh
      val left = block.getInt("left").coerceIn(0, fw).toDouble() / fw
      val top = block.getInt("top").coerceIn(0, fh).toDouble() / fh
      val right = block.getInt("right").coerceIn(0, fw).toDouble() / fw
      val bottom = block.getInt("bottom").coerceIn(0, fh).toDouble() / fh
      if (right <= left || bottom <= top) return@mapNotNull null
      val bubble = block.getString("lane")?.let {
        expo.modules.ps5translator.core.Bubble(block.getInt("rgb"),expo.modules.ps5translator.core.Lane.valueOf(it))
      }
      DetectedText(text, FrameRect(left, top, right - left, bottom - top), bubble)
    }

    smartTracker.observe(
      scan = null,
      detections = detections,
      now = now,
      cacheLookup = { smartCache.lookup(smartContext, it) },
      activeOverlays = activeOverlays,
    )

    smartTracker.applyCachedTranslations { smartCache.lookup(smartContext, it) }
    val visible = smartTracker.visible()
    retries.retain(visible.mapTo(hashSetOf()) { it.source })
    if (visible.isEmpty()) {
      if (now - lastDetected > 2500) {
        lastEnglish = ""
        lastTurkish = ""
        activeOverlays = emptyList()
        Handler(Looper.getMainLooper()).post {
          if (!enabled || epoch != systemEpoch.get()) return@post
          runCatching { TranslationOverlay.showBlocks(context, emptyList()) }
        }
      }
      return
    }
    lastDetected = now

    for (block in visible) {
      if (!enabled || epoch != systemEpoch.get()) return
      if (block.translated != null) continue
      request(context, block.source, epoch)
    }
    if (!enabled || epoch != systemEpoch.get()) return

    val updated = smartTracker.visible()
    if (frameW == 0 || frameH == 0) return
    val w = frameW
    val h = frameH
    val positioned = updated.mapNotNull { block ->
      val tr = block.translated?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
      TranslationOverlay.Block(
        text = tr,
        left = (block.rect.x * w).toInt(),
        top = (block.rect.y * h).toInt(),
        right = ((block.rect.x + block.rect.w) * w).toInt(),
        bottom = ((block.rect.y + block.rect.h) * h).toInt(),
        frameWidth = w,
        frameHeight = h,
        bubble = block.bubble,
      )
    }
    activeOverlays = updated.mapNotNull { b -> b.translated?.let { it to b.rect } }
    lastEnglish = updated.joinToString("\n") { it.source }.take(600)
    lastTurkish = positioned.joinToString("\n") { it.text }.take(600)
    Handler(Looper.getMainLooper()).post {
      if (!enabled || epoch != systemEpoch.get()) return@post
      runCatching { TranslationOverlay.showBlocks(context, positioned) }
        .onFailure { status = "overlay_error: ${it.message}" }
    }
  }
}

/** MediaProjection has no RemoteSubtitlePipeline, so resolve the same package on the archive worker. */
private class ScreenPackage(context: Context, options: TranslationOptions) : TranslationProvider {
  private val worker = TranslationArchive.get(context).lookups
  private val archive = GtaArchive.get(context.applicationContext,worker)
  private val fallback = if (options.cloudEnabled) options.engine.provider(context,options.cloudLimits) else null
  private val session = GtaSession()
  @Volatile private var closed = false
  override val available = true
  override fun prepare(): Task<Void> = Tasks.forResult(null)
  override fun translate(request: TranslationRequest): Task<String> =
    Tasks.call(worker) {
      archive.requirePackage()
      archive.lookup(request.text)
    }.onSuccessTask(worker) { result ->
      val hit = result.text
      if (hit != null) Tasks.forResult(hit)
      else if (closed || fallback == null || !fallback.available) Tasks.forException<String>(IllegalStateException("Pakette bulunamadı"))
      else {
        val attempt = TranslationAttempt()
        fallback.translate(request.copy(attempt=attempt)).addOnSuccessListener(worker) { tr ->
          if (attempt.sent) runCatching { archive.save(request.text,tr,session,0) }.onFailure { session.failed() }
        }
      }
    }
  override fun close() { closed = true; fallback?.close() }
}
