import expo.modules.ps5translator.core.*
import java.nio.ByteBuffer

// White frame on a light road. The one-pixel rails are too thin for the
// original dark-bezel vote. No image or OCR text from a user's session.
private fun daylight(cx: Int, speaker: Boolean, sides: Boolean, rows: Int): ByteBuffer {
  val p = ByteBuffer.allocate(256*144)
  for (y in 0 until 144) for (x in 0 until 256) {
    val dx = x-cx
    val level = when {
      speaker && y in 28..29 && dx in -4..3 -> 44
      sides && y in 28..121 && (dx == -26 || dx == 27) -> 142
      sides && y in 119..120 && dx in -2..2 -> 75
      y >= 42 && y < 42+rows*12 && (y-42)%12 < 2 && dx in -16..11 -> 128
      // With no body the header-only control must have no bright panel.
      // A 225 panel on 199 background has two visible edges (contrast 26).
      sides && dx in -25..26 && y in 33..115 -> 225
      else -> 199
    }
    p.put(level.toByte())
  }
  p.flip()
  return p
}

private val lines = listOf("Meet me outside.", "Bring your coat.", "I can see them.",
  "Wait by the car.", "Look behind you.")
private val targets = listOf("Dışarıda buluşalım.", "Montunu getir.", "Onları görüyorum.",
  "Arabanın yanında bekle.", "Arkana bak.")

private fun checkRows() {
  val tracker = SmartPhoneTracker(stableChat=true)
  val cache = SmartTranslationCache()
  val ctx = TranslationCacheContext()
  val original = lines.mapIndexed { i,s -> DetectedText(s,FrameRect(.12,.08+.16*i,.65,.09)) }
  var requests = 0
  fun observe(data: List<DetectedText>, at: Long) {
    tracker.observe(null,data,at,{cache.lookup(ctx,it)})
    tracker.translationRequests().forEach { (source,_) ->
      requests++
      cache.put(ctx,source,if (source in lines) targets[lines.indexOf(source)] else "Anahtarı al.")
    }
    tracker.applyCachedTranslations { cache.lookup(ctx,it) }
  }
  fun shape() = tracker.visible().map { Triple(it.id,it.rect,it.translated) }
  observe(original,0)
  val first=shape()
  check(requests==5 && first.map { it.third }==targets)
  for (i in 1..600) {
    observe(original.map { it.copy(rect=it.rect.copy(y=it.rect.y+.003*(i%3))) },100L*i)
    check(first==shape() && requests==5)
  }
  val edit=original.toMutableList()
  edit[2]=edit[2].copy(text="Take the key.")
  observe(edit,60100)
  check(requests==6 && shape()[2].third=="Anahtarı al.")
  val second=shape()
  check(second.indices.all { it==2 || first[it]==second[it] })
  observe(edit.map { it.copy(rect=it.rect.copy(y=it.rect.y-.05)) },60200)
  check(requests==6 && shape().indices.all { i ->
    val (id,r,tr)=shape()[i]
    id==second[i].first && tr==second[i].third && kotlin.math.abs(r.y-second[i].second.y+.05)<.0001
  })
  observe(original,60400)
  check(requests==6 && first==shape()) { "scroll plus edit: requests=$requests, first=$first actual=${shape()}" }
  tracker.clear()
  check(tracker.visible().isEmpty())
  println("29 phone: 600 repeat scans across 60s, 5 initial, +0 repeated, +1 edit, +0 scroll/back, stable IDs")
}

private fun checkCaption(smart: Boolean) {
  val a=SubtitleTracker(100,2)
  val b=SmartSubtitleTracker(100,2)
  var caption: SubtitleCaption?=null
  var requests=0
  var draws=0
  val cache=mutableMapOf<String,String>()
  fun observe(now: Long, source: String) {
    if (smart) b.observe(source,now,true) else a.observe(source,now,true)
    if (smart) b.expire(now,1500) else a.expire(now,1500)
    val key=if(smart) b.translationSource(now,1500) else a.translationSource(now,1500)
    val confirmed=if(smart) b.text else a.text
    val result=if(key.isEmpty()) null else cache.getOrPut(key) { requests++; targets[lines.indexOf(key)] }
    val next=SubtitleCaption.select(caption,confirmed,result,if(smart) b.seenAt else a.seenAt,now,1500,700)
    if(next!==caption) draws++
    caption=next
  }
  for (i in 0..600) {
    observe(100L*i+1,if(i==141) "" else lines[0])
    check(requests==1 && draws==1 && caption?.text==targets[0])
  }
  observe(60101,lines[1])
  check(requests==2 && draws==2 && caption?.text==targets[1])
  observe(61601,"")
  check(caption==null && draws==3 && requests==2)
  println("29 subtitle smart=$smart: 60s 1 initial, +0 repeated, +0 redraw; replacement on first read, one clear")
}

// The JS test consumes live frames from the production Kotlin WebSocket server.
private fun wire(port: Int, chat: Boolean) {
  val server = SubtitleServerCore(onChange = {})
  check(server.start(port,"127.0.0.1")==null)
  val caption = SubtitleCaption(lines[0],targets[0],1,2001)
  val lease = CaptionLease()
  val rows = targets.mapIndexed { i,s -> OverlayBox(i+1L,s,FrameRect(.65,.14+.14*i,.19,.083),PhoneScreen.LEASE_MS) }
  val message = OverlayMessage(1280,720,rows,phone=true)
  println("READY")
  try {
    while (true) {
      val cmd = readLine() ?: break
      val now = System.nanoTime()/1000000
      when (cmd) {
        "tick" -> if (chat) server.sendOverlay(message) else {
          caption.until=now+2000
          if (lease.due(caption,now)) lease.publish(server,caption,now,300)
        }
        "change" -> if (chat) server.sendOverlay(message.copy(blocks=rows.map {
          if (it.id==3L) it.copy(text="Anahtarı al.") else it
        })) else lease.publish(server,SubtitleCaption(lines[1],targets[1],now,now+2000),now,300)
        "clear" -> if (chat) server.sendOverlay(message.copy(blocks=emptyList())) else server.clearIfCurrent(targets[1])
        "quit" -> break
        else -> error("unexpected command")
      }
    }
  } finally { server.stop() }
}

fun main(args: Array<String>) {
  if(args.isNotEmpty()) { wire(args[0].toInt(),args[1]=="chat"); return }
  val d=GtaPhoneDetector()
  fun detect(p: ByteBuffer) = d.detect(p,256,144,256,1)
  val gate=GtaPhoneGate()
  val off=detect(daylight(177,false,false,0))
  check(off==null || off.score<3)
  check((detect(daylight(177,true,false,0))?.score ?: 0)<3)
  check((detect(daylight(177,false,true,0))?.score ?: 0)<3)
  var now=0L
  repeat(50) { i ->
    val screen=daylight(if(i%2==0) 177 else 65,true,true,listOf(1,5,6)[i%3])
    val hit=checkNotNull(detect(screen))
    check(d.reason=="LIGHT_HANDSET")
    repeat(6) {gate.observe(hit,now); now+=33}
    check(gate.screen!=null)
    repeat(10) {gate.observe(off,now); now+=33}
    check(gate.screen==null)
  }
  println("29 daylight: 50 opens and closes, both sides, single/inbox/chat, no activation on header alone")
  checkCaption(false)
  checkCaption(true)
  checkRows()
}
