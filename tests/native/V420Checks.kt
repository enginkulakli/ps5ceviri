import expo.modules.ps5translator.core.*

fun main() {
  val glossary = GameGlossary(listOf(GlossaryEntry("River","River")))
  check(GameDialogue.parts("River: Wait!",glossary).first().protected)
  check(GameDialogue.parts("Rose: l'm on it!",GameGlossary(emptyList())).last().text == "I'm on it!")
  check(GameDialogue.polish("Break a leg!", "Bir bacak kır!") == "Bol şans!")
  check(GameDialogue.polish("Don't break a leg!", "X") == "X")
  check(GameDialogue.polish("Break a leg!", "") == "")
  check(!TranslationQuality.usable("Respawn", "Respawn!"))
  check(!TranslationQuality.usable("Follow me","..."))
  val window = DialogueWindow()
  window.read("Any ammo?",0)
  check(window.read("I'm out!",1000) == "I'm out of ammo!")
  check(window.read("I'm out!",1300) == "I'm out of ammo!")
  window.read("Enough fuel?",2000)
  check(window.read("I'm out!",2500) == "I'm out of fuel!")
  window.read("Any ammo?",3100)
  check(window.read("I'm out!",10101) == "I'm out!")
  val w = 600
  val h = 400
  val pixels = IntArray(w*h) { 0xffffff }
  val lines = mutableListOf<OcrLine>()
  fun add(x: Int,y: Int,width: Int, color: Int, vararg words: String) {
    for (j in y until y+words.size*18+10) for (i in x until x+width) pixels[j*w+i] = color
    for ((n,word) in words.withIndex()) {
      val top = y+7+n*18
      for (j in top until top+12) for (i in x+8 until x+width-10) if ((i-x)%5 < 2 && j != top)
        pixels[j*w+i] = color xor 0xffffff
      lines += OcrLine(word,FrameRect((x+8.0)/w,top.toDouble()/h,(width-18.0)/w,12.0/h),n)
    }
  }
  add(90,80,180,0xdddddd,"See you","at the station.")
  add(250,164,145,0x0040bb,"I'm on it!")
  add(255,210,140,0x116633,"Stay put!")
  val reader = BubbleReader(w,h) { x,y -> pixels[y*w+x] }
  val messages = reader.messages(lines)
  check(messages.size == 3 && messages.all { it.bubble != null }) { messages }
  check(messages.first().text == "See you at the station.")
  check(messages.first().bubble!!.lane == Lane.LEFT && messages.last().bubble!!.lane == Lane.RIGHT)
  check(messages.first().bubble!!.darkInk && !messages.last().bubble!!.darkInk)
  check(BubbleReader(w,h) { _,_ -> 0 }.messages(lines) == SmartOcr.group(lines))
  val tracker = SmartPhoneTracker()
  val cache = SmartTranslationCache()
  val ctx = TranslationCacheContext()
  val layout = TvOverlayLayout.PhoneLayout()
  var requests = 0
  var updates = 0
  var last = emptyList<OverlayBox>()
  for (tick in 0..120) {
    tracker.observe(null,reader.messages(lines),tick*500L,{ cache.lookup(ctx,it) })
    for (b in tracker.visible().filter { it.translated == null }) {
      requests++
      cache.put(ctx,b.source,"İstasyonda görüşürüz. ".repeat(8))
    }
    tracker.applyCachedTranslations { cache.lookup(ctx,it) }
    val boxes = tracker.visible().map { OverlayBox(it.id,it.translated!!,it.rect,1000,it.bubble) }
    val placed = layout.arrangeAnchored(boxes,boxes.map { it.id }.toSet())
    check(placed.all { box -> messages.any { it.rect.overlap(box.rect) > .999 && it.rect.w == box.rect.w } })
    if (last != placed) updates++
    last = placed
  }
  check(requests == 3 && updates == 1)
  val payload = OverlayMessage(w,h,last,phone = true).encode()
  check(payload.contains("\"phone\":true"))
  val plain = last.map { it.copy(bubble = null) }
  check(!OverlayMessage(w,h,plain).encode().contains("\"phone\""))
  check(OverlayMessage(w,h,plain,phone = true).copy(blocks = plain.take(1)).encode().contains("\"phone\":true"))
  check(payload.contains("\"bubble\":{\"v\":1,\"rgb\":14540253,\"lines\":2,\"align\":\"left\"}"))
  check(!OverlayMessage(w,h,last.map { it.copy(bubble = null) }).encode().contains("\"bubble\""))
  System.getenv("CHAT_FIXTURE")?.let { java.io.File(it).writeText(payload) }
  tracker.observe(null,messages.map { it.copy(bubble = it.bubble!!.copy(rgb=it.bubble.rgb+1)) },60500)
  check(tracker.visible().map { it.bubble } == messages.map { it.bubble })
  val moved = messages.drop(1).map { it.copy(rect=it.rect.copy(y=it.rect.y-.18)) }
  tracker.observe(null,moved + DetectedText("New arrival",FrameRect(.50,.63,.2,.05)),61000,{cache.lookup(ctx,it)})
  check(tracker.visible().none { it.source == messages.first().text })
  check(tracker.visible().filter { it.translated == null }.single().source == "New arrival")
  check(tracker.visible().first().rect == moved.first().rect)
  println("4.2.0: synthetic RGB bubbles, lane, grouping, 60s/3 requests/1 layout, scroll, new arrival, fallback, context passed")
}
