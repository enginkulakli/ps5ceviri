import expo.modules.ps5translator.core.*
import java.nio.ByteBuffer

private val full = FrameRect(0.0,0.0,1.0,1.0)
private val strip = FrameRect(0.0,.72,1.0,.28)
private val corner = FrameRect(.858,.72,.116,.086)
private val center = FrameRect(.27,.56,.46,.09)

private fun controls() {
  for (label in listOf("DRINK R1","Drink RI","DRINK R","SET DESTINATION %","SELECT ✕","BACK O",
    "BACK 0","SCROLL Ⓡ","SELECT X BACK O","SCROLL SET DESTINATION X BACK O")) {
    val prompt = RemoteDialogue.Line(label,corner,.99f)
    check(RemoteDialogue.withoutPrompt(prompt,strip) { emptyList() } == null) { label }
    val projected = prompt.copy(box=RemoteDialogue.project(corner,strip))
    check(RemoteDialogue.withoutPrompt(projected,full) { emptyList() } == null)
    check(!RemoteDialogue.isPrompt(label,RemoteDialogue.project(center,strip)))
  }
  check(!RemoteDialogue.isPrompt("Get back in the car.",RemoteDialogue.project(corner,strip)))
  val cue = RemoteDialogue.Line("I'll be back.",center,.72f)
  val joined = RemoteDialogue.Line("I'll be back. DRINK R1",center.union(corner),.72f)
  check(RemoteDialogue.withoutPrompt(joined,strip) { listOf(cue,RemoteDialogue.Line("DRINK R1",corner,.94f)) } == cue)
  check(RemoteDialogue.withoutPrompt(cue,strip) { emptyList() } == cue)
  check(!RemoteDialogue.reliable(listOf(cue.copy(confidence=.40f)),200))
  check(RemoteDialogue.interval(600,600,true)==600L && RemoteDialogue.interval(300,50,true)==50L)
  println("Prompts: 10 isolated and stacked labels, crop and full frame, merged suffix, genuine speech preserved")
}

private fun rapid(smart: Boolean) {
  val a = SubtitleTracker(300,2)
  val b = SmartSubtitleTracker(300,2)
  var caption: SubtitleCaption? = null
  var changes = 0
  var scans = 0
  var now = 0L
  // Default two observations, minimum display 700ms. Each complete line lasts
  // only 200ms. Between lines the same controller prompt remains in view.
  while (now < 20000) {
    val index = now/200
    val source = "The meeting is in room $index."
    val read = listOf(RemoteDialogue.Line(source,center,.67f),
      RemoteDialogue.Line("DRINK R1",corner,.99f)).mapNotNull {
        RemoteDialogue.withoutPrompt(it,strip) { emptyList() }
      }
    val included = RemoteDialogue.select(read)
    val reliable = RemoteDialogue.reliable(included,200)
    val text = included.single().text
    val changed = if (smart) b.observe(text,now,reliable) else a.observe(text,now,reliable)
    val confirmed = if (smart) b.text else a.text
    val ready = if (smart) b.readyForPublication(now,2000) else a.readyForPublication(now,2000)
    check(confirmed==source && ready && changed==(now%200==0L))
    val next = SubtitleCaption.select(caption,confirmed,"Toplantı $index numaralı odada.",now,now,2000,700)
    if (caption !== next) changes++
    check(next?.shownAt==index*200)
    caption = next
    now += RemoteDialogue.interval(300,if(smart) b.nextScanInterval(now) else a.nextScanInterval(now),true)
    scans++
  }
  check(scans==200 && changes==100)
  println("Rapid smart=$smart: 100/100 distinct 200ms cues accepted on first read, 0 duplicate publications")
}

private fun nightFrame(cx: Int, shade: Int, slot: Boolean, panel: Boolean): ByteBuffer {
  val bytes=ByteArray(256*144)
  for (y in 0..143) for (x in 0..255) {
    val dx=x-cx
    val light=when {
      slot && y in 23..24 && dx in -4..3 -> shade-52
      panel && dx in -16..16 && y in 38..66 -> 85
      panel && dx in -21..21 && y in 28..119 -> 232
      dx in -25..25 && y in 18..126 -> shade
      else -> 91
    }
    bytes[y*256+x]=light.toByte()
  }
  return ByteBuffer.wrap(bytes)
}

private fun night() {
  val detector=GtaPhoneDetector()
  val gate=GtaPhoneGate()
  fun detect(data:ByteBuffer) = detector.detect(data,256,144,256,1)
  check((detect(nightFrame(72,120,true,false))?.score ?: 0)<3)
  check((detect(nightFrame(72,120,false,true))?.score ?: 0)<3)
  val off=ByteBuffer.allocate(256*144)
  var now=0L
  repeat(40) { cycle ->
    val cx=if(cycle%2==0) 72 else 183
    val dim=nightFrame(cx,106,true,true)
    val lit=nightFrame(cx+1,147,true,true)
    var initial: FrameRect?=null
    repeat(16) { i ->
      val hit=checkNotNull(detect(if (i%2==0) dim else lit))
      check(hit.score>=3)
      gate.observe(hit,now)
      if(i==2) initial=checkNotNull(gate.screen)
      if(i>2) check(gate.screen==initial && !gate.uncertain)
      now+=66
    }
    repeat(6){gate.observe(detect(off),now); now+=66}
    check(gate.screen==null)
  }
  println("Night handset: 40 opens and closes, alternating exposure, no in-call drop or layout drift")
}

private fun paragraph() {
  val tracker=SmartPhoneTracker(stableChat=true)
  val original="Please bring the documents to the office. Leave the car by the gate."
  val row=DetectedText(original,FrameRect(.09,.56,.80,.16))
  fun scan(value: Int) = PhoneScreen.Scan(PhoneSignature.sample(240,460){_,_->value},emptyList())
  tracker.observe(scan(216),listOf(row),0)
  tracker.applyCachedTranslations { "Belgeleri ofise getir." }
  val partial = row.copy(text="Please bring the documents to the office.",rect=row.rect.copy(h=.073))
  tracker.observe(scan(216),listOf(partial),5000)
  check(tracker.visible().single().source==original && tracker.translationRequests().isEmpty())
  tracker.observe(scan(175),listOf(partial),5200)
  check(tracker.translationRequests().single().first==partial.text)
  val panel = FrameRect(.64,.20,.185,.64)
  val body = "Belgeleri öğleden önce ofise getir. Arabayı kapının önünde bırak ve anahtarları görevliye teslim et. Sonra beni ara, sana gideceğin adresi söyleyeceğim."
  val boxes = listOf("Gizli numara","Yeni mesaj",body,"Konum").mapIndexed { i,text ->
    val local = FrameRect(.1,listOf(.02,.47,.57,.86)[i],.80,if(i==2) .16 else .026)
    val box = OverlayBox(10L+i,text,ScreenChat.anchor(panel,local),14000,Bubble(0x748dc9,Lane.LEFT,if(i==2) 7 else 1))
    val readable = ScreenChat.readable(box)
    check(readable.rect.y==box.rect.y && readable.bubble?.rgb==0x102138)
    readable
  }
  System.getenv("GTA_FIXTURE")?.let {
    java.io.File("$it.long").writeText(OverlayMessage(1280,720,boxes,phone=true).encode())
  }
  println("Paragraph: unchanged pixels + partial OCR kept the row, real shortened message requested once")
}

fun main() {
  controls()
  rapid(false)
  rapid(true)
  night()
  paragraph()
}
