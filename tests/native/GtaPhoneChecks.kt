import expo.modules.ps5translator.core.*
import java.nio.ByteBuffer
import kotlin.math.abs

private val detector = GtaPhoneDetector()

// A luma fixture, including the padding and offset a decoder plane can have.
private fun fixture(x0: Int = 105, y0: Int = 26, w: Int = 46, h: Int = 92,
                    frame: Boolean = true, status: Boolean = true, bubbles: Boolean = true,
                    cards: Boolean = false, scenery: Boolean = false, twin: Boolean = false,
                    separator: Boolean = false, scale: Int = 1, noise: Int = 0, seed: Int = 0, lean: Double = 0.0): GtaPhoneDetector.Hit? {
  val width = 256 * scale
  val height = 144 * scale
  val stride = width * 2 + 32
  val bytes = ByteBuffer.allocate((height+3)*stride+5).position(5)
  val random = kotlin.random.Random(seed)
  for (y in 0 until height) for (x in 0 until width) {
    val j = y/scale-y0
    val i = (if (twin && x/scale >= 128) x/scale-128 else x/scale)-x0-((j-h/2)*lean).toInt()
    val v = when {
      i !in 0 until w || j !in 0 until h ->
        if (frame && i in -3..w+2 && j in -7..h+8) 32 else if (scenery) random.nextInt(16,225) else 155
      cards && j%20 in 16..19 -> 32
      separator && j == 4 -> 25
      status && j in 3..5 && (i in 3..7 || i in w-9..w-4) -> 62
      bubbles && j in h/3..h/3+10 && i in 4..w*2/3 -> 138
      bubbles && j in h/2..h/2+11 && i in w/3..w-5 -> 78
      else -> 235
    }
    bytes.put(5 + (3+y)*stride + (4+x)*2, (v+random.nextInt(-noise,noise+1)).coerceIn(0,255).toByte())
  }
  return detector.detect(bytes,width,height,stride,2,4,3).also { check(bytes.position()==5) }
}

fun main() {
  val hit = checkNotNull(fixture())
  checkAutomaticChat(hit)
  check(hit.score == 4) { hit }
  check(fixture(status=false, bubbles=false)!!.score == 2)
  check(fixture(frame=false, bubbles=false)!!.score == 2)
  check(fixture(frame=false)!!.score == 3)
  check(fixture(bubbles=false)!!.score == 3)
  check(fixture(status=false)!!.score == 3)
  check((fixture(cards=true)?.score ?: 0) < 3)
  check(fixture(x0=37,twin=true) == null)
  check(fixture(status=false,bubbles=false,separator=true)!!.score == 2)
  check(fixture(w=104,h=46) == null)
  check(fixture(w=65,h=72) == null)
  check(detector.detect(ByteBuffer.allocate(10),1280,720,1280,1)==null)
  var positives = 0
  var falseAlarms = 0
  for (i in 0 until 36) {
    val x = 18+(i*31)%167
    val y = 13+i%18
    val scale = if (i%6==0) 5 else 1
    val lean = listOf(0.0,-.05,.10)[i%3]
    val sample = fixture(x,y,scale=scale,seed=i,noise=7,lean=lean)
    if (sample != null && sample.score >= 3 && abs(sample.screen.cx-(x+23)/256.0)<.025 &&
        abs(sample.screen.cy-(y+46)/144.0)<.035) positives++
    val empty = fixture(x,y,status=false,bubbles=false,noise=7,seed=i,lean=lean)
    if ((empty?.score ?: 0)>=3) falseAlarms++
  }
  println("GTA visual fixtures: $positives/36 handsets, $falseAlarms/36 false alarms")
  check(positives == 36 && falseAlarms == 0)
  val inScene = (0 until 36).count { seed ->
    val sample = fixture(scenery=true,seed=seed)
    sample != null && sample.score >= 3 && abs(sample.screen.cy-.5)<.035
  }
  println("GTA: $inScene/36 handsets with a textured background")
  check(inScene == 36)
  val gate = GtaPhoneGate()
  for (mask in 0..15) {
    gate.reset()
    val candidate = hit.copy(frame=mask and 1 != 0, edges=mask and 2 != 0,
      status=mask and 4 != 0, bubbles=mask and 8 != 0)
    repeat(3) { i ->
      gate.observe(candidate, i*33L)
      check((gate.screen != null) == (i==2 && Integer.bitCount(mask)>=3))
    }
  }
  gate.reset()
  gate.observe(hit, 0)
  check(gate.due(1))
  gate.observe(hit,33)
  gate.observe(null,66)
  gate.observe(hit,99)
  gate.observe(hit,132)
  check(gate.screen == null)
  gate.observe(hit,900)
  check(gate.screen == null)
  gate.observe(hit,933)
  gate.observe(hit,966)
  check(gate.screen != null && !gate.due(1000))
  val chat = SmartPhoneTracker(stableChat=true)
  val local = FrameRect(.09,.31,.65,.11)
  val text = DetectedText("Bring the key.",local)
  val second = DetectedText("Where are you?",local.copy(y=.56))
  val pair = listOf(text,second)
  chat.observe(null,pair,1000)
  check(chat.translationRequests().size == 2)
  chat.applyCachedTranslations { if (it==text.text) "Anahtarı getir." else "Neredesin?" }
  val translated = chat.visible()
  val before = gate.project(local)
  gate.observe(hit.copy(screen=hit.screen.copy(x=hit.screen.x+.11,y=hit.screen.y-.06)),1150)
  chat.observe(null,pair,1150)
  check(chat.translationRequests().isEmpty() && chat.visible().map { it.translated } == translated.map { it.translated })
  val after = gate.project(local)
  check(abs(after.x-before.x-.11)<1e-6 && abs(after.y-before.y+.06)<1e-6)
  val distant = hit.copy(screen=hit.screen.copy(x=.07))
  gate.observe(distant,1183)
  gate.observe(distant,1216)
  check(gate.uncertain && gate.project(local)==after)
  gate.observe(distant,1249)
  check(!gate.uncertain && gate.screen==distant.screen && gate.project(local).x < before.x)
  gate.observe(hit.copy(screen=distant.screen.copy(x=.072)),1282)
  check(gate.screen==distant.screen)
  check(chat.translationRequests().isEmpty())
  chat.observe(null,listOf(text,second.copy(text="Wait for me.")),1300)
  check(chat.translationRequests().single().first == "Wait for me.")
  gate.observe(null,1400)
  gate.observe(null,1433)
  check(gate.uncertain && gate.screen != null)
  gate.observe(distant,1466)
  check(!gate.uncertain && gate.screen != null)
  repeat(3) { gate.observe(null,1650+it*33L) }
  check(gate.screen==null && gate.project(local)==local)
  println("GTA: 16 signal combinations, consecutive frames, interruptions, movement, independent translation and exit passed")
}

// Run a minute of decoder timestamps through the production gate, tracker,
// cache and wire encoder. The OCR rows and the translation results are fixtures.
private fun checkAutomaticChat(hit: GtaPhoneDetector.Hit) {
  val gate = GtaPhoneGate()
  val tracker = SmartPhoneTracker(stableChat = true)
  val cache = SmartTranslationCache()
  val ctx = TranslationCacheContext()
  val source = listOf("Bring the key.", "Meet me at the bridge.", "Floor it!", "Watch your back.", "Where are you?")
  val target = listOf("Anahtarı getir.", "Köprüde buluşalım.", "Gazı kökle!", "Arkayı kolla.", "Neredesin?")
  var requests = 0
  var layouts = 0
  var previous = emptyList<OverlayBox>()
  var probes = 0
  fun boxes() = tracker.visible().map {
    OverlayBox(it.id, checkNotNull(it.translated), gate.sideAnchor(it.rect), PhoneScreen.LEASE_MS, it.bubble)
  }
  for (frame in 0..1800) {
    val now = frame*1000L/30
    if (gate.due(now)) {
      probes++
      gate.observe(hit.copy(screen=hit.screen.copy(x=hit.screen.x+(frame%2)*.003)), now)
    }
    if (frame < 2) { check(gate.screen == null); continue }
    check(gate.screen != null)
    if ((frame-2)%15 != 0) continue
    val rows = source.mapIndexed { i,text ->
      val incoming = i%2==0
      DetectedText(text, FrameRect(if (incoming) .06 else .48, .14+i*.158, if (incoming) .73 else .45, .10),
        Bubble(if(incoming) 0xdde1e8 else 0x0862cf, if(incoming) Lane.LEFT else Lane.RIGHT))
    }
    tracker.observe(null,rows,now,{ cache.lookup(ctx,it) })
    for ((line,_) in tracker.translationRequests()) {
      requests++
      cache.put(ctx,line,target[source.indexOf(line)])
    }
    tracker.applyCachedTranslations { cache.lookup(ctx,it) }
    val next = boxes()
    if (previous != next) layouts++
    check(next.size == 5 && requests == 5 && layouts == 1)
    previous = next
  }
  check(probes in 350..410)
  fun encode() = OverlayMessage(1280,720,boxes(),phone=true).encode()
  val first = encode()
  val left = hit.copy(screen=hit.screen.copy(x=.08))
  repeat(3) { gate.observe(left, 60200+it*33L) }
  check(gate.screen == left.screen && tracker.translationRequests().isEmpty())
  val moved = encode()
  check(first != moved && boxes().all { it.rect.x == .08 && it.rect.w == left.screen.w })
  System.getenv("GTA_FIXTURE")?.let { java.io.File(it).writeText("[$first,$moved]") }
  println("GTA 60s simulation: 1801 frames, $probes probes, 5 initial requests, zero repeats, one initial layout, move reused all 5")
}
