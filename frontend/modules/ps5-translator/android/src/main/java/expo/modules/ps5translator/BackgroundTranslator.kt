package expo.modules.ps5translator

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import expo.modules.ps5translator.core.DetectedText
import expo.modules.ps5translator.core.FrameRect
import expo.modules.ps5translator.core.SmartPhoneTracker
import expo.modules.ps5translator.core.SmartTranslationCache
import expo.modules.ps5translator.core.TranslationCacheContext
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Native OCR + offline EN→TR pipeline for MediaProjection screen capture.
 * Classic mode preserves the exact 4.0.2 behavior; Smart mode enables block tracking,
 * semantic-safe cache reuse, and self-OCR feedback loop prevention.
 */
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
  private var translator: Translator? = null
  private var ready = false
  private val cache = object : LinkedHashMap<String, String>(128, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 150
  }
  private val smartTracker = SmartPhoneTracker(maxMessages = 24, maxMissedScans = 2, missGraceMs = 2400L)
  private val smartCache = SmartTranslationCache(maxEntries = 384, maxTotalChars = 120_000)
  private val smartContext = TranslationCacheContext(sourceLang = "en", targetLang = "tr", engine = "offline", gameId = "screen")
  private var activeOverlays: List<Pair<String, FrameRect>> = emptyList()

  fun setSmartMode(enabledSmart: Boolean) {
    if (smartMode == enabledSmart) return
    smartMode = enabledSmart
    systemEpoch.incrementAndGet()
    executor.execute {
      smartTracker.clear()
      activeOverlays = emptyList()
    }
  }

  fun start(context: Context) {
    enabled = true
    status = if (ready) "running" else "downloading_model"
    executor.execute {
      try {
        if (translator == null) {
          translator = Translation.getClient(
            TranslatorOptions.Builder()
              .setSourceLanguage(TranslateLanguage.ENGLISH)
              .setTargetLanguage(TranslateLanguage.TURKISH)
              .build()
          )
        }
        Tasks.await(
          translator!!.downloadModelIfNeeded(DownloadConditions.Builder().build()),
          180, TimeUnit.SECONDS
        )
        ready = true
        status = "running"
      } catch (e: Exception) {
        status = "model_error: ${e.message}"
        Log.e("BackgroundTranslator", "Offline model unavailable", e)
      }
    }
  }

  fun stop(context: Context) {
    enabled = false
    status = "stopped"
    lastEnglish = ""
    lastTurkish = ""
    systemEpoch.incrementAndGet()
    executor.execute {
      smartTracker.clear()
      activeOverlays = emptyList()
    }
    Handler(Looper.getMainLooper()).post { runCatching { TranslationOverlay.show(context, "") } }
  }

  fun process(context: Context, frame: String) {
    if (!enabled || !ready || !busy.compareAndSet(false, true)) return
    val now = android.os.SystemClock.elapsedRealtime()
    val minSpacing = if (smartMode) 1100L else 1600L
    if (now - lastProcessed < minSpacing) {
      busy.set(false)
      return
    }
    lastProcessed = now
    val useSmart = smartMode
    val epoch = systemEpoch.get()
    executor.execute {
      try {
        if (useSmart) processSmart(context, frame, epoch)
        else processClassic(context, frame, epoch)
      } catch (e: Exception) {
        status = "translation_error: ${e.message}"
        Log.e("BackgroundTranslator", "OCR/translation failed", e)
      } finally {
        busy.set(false)
      }
    }
  }

  private fun processClassic(context: Context, frame: String, epoch: Long) {
    val blocks = ScreenTextRecognizer.recognize(frame)
    val detected = blocks.mapNotNull { block ->
      val source = block.getString("text")?.trim()?.replace("\n", " ") ?: ""
      if (source.length < 2 || !source.any(Char::isLetter)) null
      else source to block
    }.take(24)
    if (detected.isEmpty()) {
      if (android.os.SystemClock.elapsedRealtime() - lastDetected > 2500) {
        lastEnglish = ""
        lastTurkish = ""
        Handler(Looper.getMainLooper()).post {
          runCatching { TranslationOverlay.showBlocks(context, emptyList()) }
        }
      }
      return
    }
    lastDetected = android.os.SystemClock.elapsedRealtime()
    val positioned = ArrayList<TranslationOverlay.Block>()
    for ((source, block) in detected) {
      if (!enabled || epoch != systemEpoch.get()) return
      val translated = cache[source] ?: Tasks.await(
        translator!!.translate(source), 12, TimeUnit.SECONDS
      ).also { cache[source] = it }
      if (translated.isBlank()) continue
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
      runCatching { TranslationOverlay.showBlocks(context, positioned) }
        .onFailure { status = "overlay_error: ${it.message}" }
    }
  }

  private fun processSmart(context: Context, frame: String, epoch: Long) {
    val rawBlocks = ScreenTextRecognizer.recognize(frame)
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
      DetectedText(text, FrameRect(left, top, right - left, bottom - top))
    }

    smartTracker.observe(
      scan = null,
      detections = detections,
      now = now,
      cacheLookup = { smartCache.lookup(smartContext, it) },
      activeOverlays = activeOverlays,
    )

    val visible = smartTracker.visible()
    if (visible.isEmpty()) {
      if (now - lastDetected > 2500) {
        lastEnglish = ""
        lastTurkish = ""
        activeOverlays = emptyList()
        Handler(Looper.getMainLooper()).post {
          runCatching { TranslationOverlay.showBlocks(context, emptyList()) }
        }
      }
      return
    }
    lastDetected = now

    for (block in visible) {
      if (!enabled || epoch != systemEpoch.get()) return
      if (block.translated != null) continue
      val cached = smartCache.lookup(smartContext, block.source)
      val translated = if (cached != null) {
        cached
      } else {
        Tasks.await(translator!!.translate(block.source), 12, TimeUnit.SECONDS).trim()
          .also { if (it.isNotEmpty()) smartCache.put(smartContext, block.source, it) }
      }
      if (translated.isNotEmpty()) {
        smartTracker.applyDelayedTranslation(block.id, block.generation, block.source, translated)
      }
    }
    if (!enabled || epoch != systemEpoch.get()) return

    val updated = smartTracker.visible()
    val w = if (frameW > 0) frameW else 1080
    val h = if (frameH > 0) frameH else 1920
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
      )
    }
    activeOverlays = updated.mapNotNull { b -> b.translated?.let { it to b.rect } }
    lastEnglish = updated.joinToString("\n") { it.source }.take(600)
    lastTurkish = positioned.joinToString("\n") { it.text }.take(600)
    Handler(Looper.getMainLooper()).post {
      runCatching { TranslationOverlay.showBlocks(context, positioned) }
        .onFailure { status = "overlay_error: ${it.message}" }
    }
  }
}
