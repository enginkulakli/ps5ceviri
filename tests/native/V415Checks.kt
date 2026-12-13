import expo.modules.ps5translator.core.*

fun verify415() {
  check(!TranslationQuality.usable("Follow me", "Follow me"))
  check(!TranslationQuality.usable("Hello", " "))
  check(TranslationQuality.usable("Kratos", "Kratos"))
  check(TranslationQuality.usable("New York", "New York"))
  check(TranslationQuality.usable("Open", "Open", GameGlossary(listOf(GlossaryEntry("Open", "Open")))))
  check(!SmartTextMatcher.areEquivalent("Time 1:30", "Time 1.30"))
  val retries = TranslationRetries()
  retries.fail("a", 0, false)
  check(retries.blocked("a", 349) && !retries.blocked("a", 350))
  retries.fail("a", 350, false)
  retries.fail("a", 1550, false)
  check(retries.blocked("a", 60000) && retries.next(60000) == null)
  retries.retain(emptySet())
  check(!retries.blocked("a", 60001))

  val rect = FrameRect(.61, .31, .21, .065)
  val image = PhoneSignature.sample(1280, 720) { _, _ -> 100 }
  val phone = SmartPhoneTracker()
  phone.observe(checkNotNull(phone.inspect(image, 0)), emptyList(), 0)
  val retry = checkNotNull(phone.inspect(image, 1800))
  val item = DetectedText("Meet me at the pier.", rect)
  val ram = SmartTranslationCache()
  val ctx = TranslationCacheContext()
  val layout = TvOverlayLayout.PhoneLayout()
  var requests = 0
  var updates = 0
  var last = emptyList<OverlayBox>()
  for (step in 0..120) {
    val jitter = item.copy(rect = rect.copy(x = rect.x + (step % 2) * .002))
    phone.observe(retry, listOf(jitter), 1800L + step * 500L, { ram.lookup(ctx, it) })
    for (block in phone.visible().filter { it.translated == null }) {
      requests++
      ram.put(ctx, block.source, "İskelede buluşalım.")
    }
    phone.applyCachedTranslations { ram.lookup(ctx, it) }
    val boxes = layout.arrangeAnchored(phone.visible().map { OverlayBox(it.id, checkNotNull(it.translated), it.rect, 0L) })
    if (boxes != last) updates++
    last = boxes
  }
  check(requests == 1 && updates == 1 && last.single().rect.distance(rect) < .001)
  val moved = item.copy(rect = rect.copy(y = .1))
  phone.observe(retry, listOf(moved), 62500, { ram.lookup(ctx, it) })
  check(phone.visible().any { it.rect.y == .1 && it.translated != null })
  phone.observe(retry, emptyList(), 63000)
  phone.observe(checkNotNull(phone.inspect(image, 63500)), emptyList(), 63500)
  check(phone.visible().isEmpty())
  check(ScreenOnPolicy.active(true, true, true, false, false, false))
  check(ScreenOnPolicy.active(true, true, false, false, true, true))
  check(!ScreenOnPolicy.active(false, true, true, false, true, true))
  check(!ScreenOnPolicy.active(true, false, true, false, true, true))
  check(!ScreenOnPolicy.active(true, true, true, true, false, false))
  check(!ScreenOnPolicy.active(true, true, false, false, false, true))
  check(!ScreenOnPolicy.active(true, true, false, false, true, false))
  println("4.1.5: 60s static phone, one translation request, one layout change, OCR retry, movement, removal, cache validation and screen policy passed")
}
