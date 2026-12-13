import expo.modules.ps5translator.core.DetectedText
import expo.modules.ps5translator.core.FrameRect
import expo.modules.ps5translator.core.PhoneSignature
import expo.modules.ps5translator.core.SmartOverlayTracker
import expo.modules.ps5translator.core.SmartPhoneTracker
import expo.modules.ps5translator.core.SmartSubtitleTracker
import expo.modules.ps5translator.core.SmartTextMatcher
import expo.modules.ps5translator.core.SmartTranslationCache
import expo.modules.ps5translator.core.SubtitleTracker
import expo.modules.ps5translator.core.TranslationAttempts
import expo.modules.ps5translator.core.TranslationCacheContext

fun main() {
  verify415()
  verifySmartTextMatcher()
  verifySmartCacheAndContextIsolation()
  verifySmartSubtitleScenarios()
  verifySmartPhoneScenarios()
  verifySmartFullscreenScenarios()
  verifySystemSwitchAndAttempts()
  runClassicVsSmartBenchmark()
  println("V4.1.0 Smart Translation JVM suite: ALL PASSED")
}

private fun verifySmartTextMatcher() {
  // Minor OCR character, punctuation, whitespace, casing noise -> equivalent
  check(SmartTextMatcher.areEquivalent("Follow the lantern east.", "Follow the lantern east,"))
  check(SmartTextMatcher.areEquivalent("Follow the lantern east.", "Follow  the Lantern east..."))
  check(SmartTextMatcher.areEquivalent("Follow the lantern east.", "| Follow the lantem east."))
  check(SmartTextMatcher.areEquivalent("Follow the lantern east.", "Follow the Iantern east."))
  check(SmartTextMatcher.areEquivalent("Follow the lantern east.", "Follow the lanterh east."))
  check(SmartTextMatcher.areEquivalent("Meet me at the pier tonight.", "Meet me at the pier toniqht"))

  // Semantic-safety guards: numbers, negations, polarity, speakers, short words, two-line edits -> DISTINCT
  check(!SmartTextMatcher.areEquivalent("You have 5 minutes.", "You have 6 minutes."))
  check(!SmartTextMatcher.areEquivalent("Level 10 unlocked", "Level 12 unlocked"))
  check(!SmartTextMatcher.areEquivalent("I can help you.", "I can't help you."))
  check(!SmartTextMatcher.areEquivalent("Do it now.", "Don't do it now."))
  check(!SmartTextMatcher.areEquivalent("Turn left at the bridge.", "Turn right at the bridge."))
  check(!SmartTextMatcher.areEquivalent("Press X to open the door.", "Press X to close the door."))
  check(!SmartTextMatcher.areEquivalent("The room is cold.", "The room is gold."))
  check(!SmartTextMatcher.areEquivalent("The light is still on.", "The night is still on."))
  check(!SmartTextMatcher.areEquivalent("Take the wide path home.", "Take the side path home."))
  check(!SmartTextMatcher.areEquivalent("Kratos: Stay here.", "Atreus: Stay here."))
  check(!SmartTextMatcher.areEquivalent("Run!", "Sun!"))
  check(!SmartTextMatcher.areEquivalent("Go!", "No!"))
  check(!SmartTextMatcher.areEquivalent("Hello there.\nHow are you?", "Hello there.\nWhere are you?"))
  check(SmartTextMatcher.areEquivalent("Hello there.\nHow are you?", "Hello there,\nHow are you?"))
}

private fun verifySmartCacheAndContextIsolation() {
  val cache = SmartTranslationCache(maxEntries = 10, maxTotalChars = 2000)
  val offlineEnTr = TranslationCacheContext("en", "tr", "offline", "v3-a", "game1")
  val cloudEnTr = TranslationCacheContext("en", "tr", "google_cloud", "v3-a", "game1")
  val offlineDeTr = TranslationCacheContext("de", "tr", "offline", "v3-a", "game1")
  val glossaryChanged = TranslationCacheContext("en", "tr", "offline", "v3-b", "game1")

  cache.put(offlineEnTr, "Follow the lantern east.", "Feneri doğuya takip et.")
  check(cache.lookup(offlineEnTr, "Follow the lantern east,") == "Feneri doğuya takip et.")
  check(cache.lookup(offlineEnTr, "Follow the lantem east.") == "Feneri doğuya takip et.")
  check(cache.lookup(offlineEnTr, "Follow the lanterh east.") == "Feneri doğuya takip et.")
  // Never conflate semantically different texts in cache
  check(cache.lookup(offlineEnTr, "Follow the lantern west.") == null)
  // Engine, language, and glossary isolation
  check(cache.lookup(cloudEnTr, "Follow the lantern east.") == null)
  check(cache.lookup(offlineDeTr, "Follow the lantern east.") == null)
  check(cache.lookup(glossaryChanged, "Follow the lantern east.") == null)

  // Memory bound enforcement
  for (i in 1..25) {
    cache.put(offlineEnTr, "Message number $i for bounded memory test.", "Sınırlı bellek testi mesajı $i.")
  }
  val stats = cache.stats()
  check(stats.size <= 10 && stats.estimatedChars <= 2000)
}

private fun verifySmartSubtitleScenarios() {
  val tracker = SmartSubtitleTracker(300, 2)
  check(!tracker.observe("Follow the lantern east.", 100))
  check(tracker.observe("Follow the lantern east,", 200))
  val gen1 = tracker.generation
  check(tracker.text == "Follow the lantern east.")

  // 100 consecutive noisy reads must NOT trigger a new subtitle change or generation bump
  val variants = listOf(
    "Follow the lantern east.",
    "Follow the lantern east,",
    "Follow  the Lantern east",
    "Follow the lantem east.",
    "Follow the Iantern east.",
    "Follow the lanterh east.",
  )
  for (i in 1..100) {
    val raw = variants[i % variants.size]
    check(!tracker.observe(raw, 200L + i * 180L))
    check(tracker.generation == gen1)
  }

  // Temporary OCR dropout does not drop the subtitle before TTL
  check(!tracker.observe("", 18_400L))
  check(tracker.readyForPublication(18_400L, 2000L))

  // Real change (number/negation/speaker/two-line) detected rapidly
  check(tracker.observe("You have 5 minutes.", 18_600L, reliable = true))
  check(tracker.generation == gen1 + 1)
  check(tracker.observe("You have 6 minutes.", 18_800L, reliable = true))
  check(tracker.generation == gen1 + 2)
  check(tracker.observe("I can help you.", 19_000L, reliable = true))
  check(tracker.observe("I can't help you.", 19_200L, reliable = true))
  check(tracker.observe("Kratos: Wait here.", 19_400L, reliable = true))
  check(tracker.observe("Atreus: Wait here.", 19_600L, reliable = true))
  check(tracker.observe("Line one.\nStay calm.", 19_800L, reliable = true))
  check(tracker.observe("Line one.\nRun away now!", 20_000L, reliable = true))

  // Expiry clears promptly once subtitle actually disappears
  check(!tracker.expire(21_000L, 2000L))
  check(tracker.expire(22_000L, 2000L))
  check(tracker.text.isEmpty())
}

private fun verifySmartPhoneScenarios() {
  val cache = SmartTranslationCache()
  val ctx = TranslationCacheContext("en", "tr", "offline", "v3", "phone")
  val phone = SmartPhoneTracker(maxMessages = 24, maxMissedScans = 2, missGraceMs = 1600L)
  var translations = 0
  fun translateMissing() {
    for (b in phone.visible()) {
      if (b.translated != null) continue
      val hit = cache.lookup(ctx, b.source)
      val tr = hit ?: run {
        translations++
        val out = "TR:${b.source}"
        cache.put(ctx, b.source, out)
        out
      }
      phone.applyDelayedTranslation(b.id, b.generation, b.source, tr)
    }
  }

  val b1 = DetectedText("Hey, meet me at the pier.", FrameRect(.65, .20, .24, .05))
  val b2 = DetectedText("Bring the key with you.", FrameRect(.65, .32, .24, .05))
  val b3 = DetectedText("We leave in 5 minutes.", FrameRect(.65, .44, .24, .05))

  phone.observe(null, listOf(b1, b2, b3), 0L, cacheLookup = { cache.lookup(ctx, it) })
  translateMissing()
  check(translations == 3 && phone.visible().size == 3)
  val origIds = phone.visible().map { it.id }
  val origRects = phone.visible().map { it.rect }

  // Small box jitter (< 1.2%) + OCR char/punctuation noise -> 0 re-translations, exact pinned rects!
  phone.observe(
    null,
    listOf(
      DetectedText("Hey, meet me at the pier,", FrameRect(.654, .203, .244, .052)),
      DetectedText("Bring the key with you", FrameRect(.648, .318, .238, .049)),
      DetectedText("We leave in 5 minutes", FrameRect(.652, .442, .242, .051)),
    ),
    450L,
    cacheLookup = { cache.lookup(ctx, it) },
  )
  translateMissing()
  check(translations == 3)
  check(phone.visible().map { it.id } == origIds)
  check(phone.visible().map { it.rect } == origRects)

  // Self-OCR feedback loop guard: overlay's own Turkish text captured by OCR must be ignored!
  val activeOverlays = phone.visible().map { it.translated!! to it.rect }
  phone.observe(
    null,
    listOf(
      b1,
      b2,
      b3,
      DetectedText("TR:Hey, meet me at the pier.", FrameRect(.651, .201, .24, .05)),
    ),
    900L,
    cacheLookup = { cache.lookup(ctx, it) },
    activeOverlays = activeOverlays,
  )
  translateMissing()
  check(phone.visible().size == 3 && translations == 3)

  // Scroll up: b1 scrolls off, b2 & b3 move up, b4 enters -> ONLY b4 translated!
  val b4 = DetectedText("Don't forget the map.", FrameRect(.65, .44, .24, .05))
  phone.observe(
    null,
    listOf(
      b2.copy(rect = FrameRect(.65, .20, .24, .05)),
      b3.copy(rect = FrameRect(.65, .32, .24, .05)),
      b4,
    ),
    1500L,
    cacheLookup = { cache.lookup(ctx, it) },
  )
  translateMissing()
  check(translations == 4)
  // After miss grace expires (2nd miss or >1600ms), scrolled-off b1 is cleanly removed
  phone.observe(
    null,
    listOf(
      b2.copy(rect = FrameRect(.65, .20, .24, .05)),
      b3.copy(rect = FrameRect(.65, .32, .24, .05)),
      b4,
    ),
    3500L,
    cacheLookup = { cache.lookup(ctx, it) },
  )
  check(phone.visible().size == 3 && phone.visible().none { it.source == b1.text })

  // Scroll back down: b1 re-enters -> served from cache with ZERO new translation calls!
  phone.observe(null, listOf(b1, b2, b3), 4200L, cacheLookup = { cache.lookup(ctx, it) })
  translateMissing()
  check(translations == 4)
  check(phone.visible().any { it.source == b1.text && it.translated == "TR:${b1.text}" })

  // Delayed translation response for an older generation must NEVER overwrite updated text!
  val targetBlock = phone.visible().first { it.source == b3.text }
  val staleId = targetBlock.id
  val staleGen = targetBlock.generation
  val b3Changed = DetectedText("We leave in 8 minutes.", b3.rect)
  phone.observe(null, listOf(b1, b2, b3Changed), 4700L, cacheLookup = { cache.lookup(ctx, it) })
  val appliedStale = phone.applyDelayedTranslation(staleId, staleGen, b3.text, "YANLIŞ ESKİ ÇEVİRİ")
  check(!appliedStale)
  check(phone.visible().first { it.id == staleId }.translated == null)
  translateMissing()
  check(translations == 5)
  check(phone.visible().first { it.id == staleId }.translated == "TR:We leave in 8 minutes.")

  // Soft PhoneSignature similarity tolerates minor compression jitter without triggering false full scan
  val cleanFrame = PhoneSignature.sample(960, 540) { x, y -> if (x in 600..850 && y in 100..150) 200 else 40 }
  val noisyFrame = PhoneSignature.sample(960, 540) { x, y -> if (x in 600..850 && y in 100..150) 205 else 42 }
  check(cleanFrame.regionSimilar(noisyFrame, FrameRect(.62, .18, .26, .10)))
  val changedFrame = PhoneSignature.sample(960, 540) { x, y -> if (x in 600..850 && y in 100..150) 60 else 40 }
  check(!cleanFrame.regionSimilar(changedFrame, FrameRect(.62, .18, .26, .10)))
}

private fun verifySmartFullscreenScenarios() {
  val tracker = SmartOverlayTracker(maxMissedStatic = 2)
  val menu1 = DetectedText("Press X to continue.", FrameRect(.10, .20, .22, .04))
  val menu2 = DetectedText("Inventory management", FrameRect(.10, .30, .22, .04))
  tracker.observe(listOf(menu1, menu2), 0L, 2000L)
  val id1 = tracker.alive(0L, 2000L).first { it.text == menu1.text }.id
  val id2 = tracker.alive(0L, 2000L).first { it.text == menu2.text }.id

  // Minor OCR jitter keeps same IDs & canonical keys
  tracker.observe(
    listOf(
      DetectedText("Press X to continue,", FrameRect(.103, .202, .222, .041)),
      DetectedText("lnventory management", FrameRect(.099, .299, .221, .040)),
    ),
    500L,
    2000L,
  )
  val after = tracker.alive(500L, 2000L)
  check(after.map { it.id }.toSet() == setOf(id1, id2))

  // Temporary 1-frame OCR miss on static region preserves item; scene change removes immediately
  tracker.observe(listOf(menu1), 1000L, 2000L, sceneChanged = false) { false }
  check(tracker.alive(1000L, 2000L).size == 2)
  tracker.observe(emptyList(), 1500L, 2000L, sceneChanged = true)
  check(tracker.alive(1500L, 2000L).isEmpty())
}

private fun verifySystemSwitchAndAttempts() {
  val attempts = TranslationAttempts(2)
  check(attempts.room == 2)
  val a1 = attempts.start("old-classic-key")
  var cancelled = false
  a1.attach { cancelled = true }
  attempts.clear()
  check(cancelled && !attempts.busy)
  attempts.setLimit(4)
  check(attempts.room == 4)
}

private fun runClassicVsSmartBenchmark() {
  // Synthetic 100-frame noisy subtitle + multi-block phone comparison (Classic 4.0.2 vs Smart 4.1.0)
  val subtitleFrames = buildList {
    val jitter = listOf(
      "Follow the lantern east.",
      "Follow the lantern east,",
      "Follow  the Lantern east",
      "Follow the lantem east.",
      "Follow the Iantern east.",
      "Follow the lanterh east.",
    )
    repeat(100) { i -> add(jitter[i % jitter.size]) }
    add("You have 5 minutes.")
    add("You have 5 minutes.")
    add("You have 6 minutes.")
    add("You have 6 minutes.")
    add("I can help you.")
    add("I can help you.")
    add("I can't help you.")
    add("I can't help you.")
  }

  val classicTracker = SubtitleTracker(300, 2)
  val classicCache = HashMap<String, String>()
  var classicRequests = 0
  var classicHits = 0
  for ((idx, frame) in subtitleFrames.withIndex()) {
    val now = idx * 200L
    classicTracker.observe(frame, now)
    val req = classicTracker.translationSource(now, 2000L)
    if (req.isNotEmpty()) {
      if (req in classicCache) classicHits++
      else {
        classicRequests++
        classicCache[req] = "TR:$req"
      }
    }
  }

  val smartTracker = SmartSubtitleTracker(300, 2)
  val smartCache = SmartTranslationCache()
  val ctx = TranslationCacheContext()
  var smartRequests = 0
  for ((idx, frame) in subtitleFrames.withIndex()) {
    val now = idx * 200L
    smartTracker.observe(frame, now)
    val req = smartTracker.translationSource(now, 2000L)
    if (req.isNotEmpty()) {
      if (smartCache.lookup(ctx, req) == null) {
        smartRequests++
        smartCache.put(ctx, req, "TR:$req")
      }
    }
  }

  // Real distinct subtitles in fixture = 5 (Follow..., 5 min, 6 min, can, can't)
  check(smartRequests == 5) { "Expected 5 smart requests, got $smartRequests" }
  check(classicRequests > smartRequests) { "Expected smart ($smartRequests) < classic ($classicRequests)" }
  println(
    "Synthetic 108-frame subtitle benchmark: Classic=$classicRequests requests (unnecessary=${classicRequests - 5}), " +
      "Smart=$smartRequests requests (unnecessary=0), SmartCacheHitRate=${"%.1f".format(smartCache.stats().hitRate * 100)}%",
  )
}
