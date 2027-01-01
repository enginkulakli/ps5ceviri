import expo.modules.ps5translator.core.*

private val variants = listOf(
  "Hi, Joe." to "Hi Joe,",
  "Where, now?" to "Where. now?",
  "Wait, 15 minutes." to "Wait 15 minutes,",
  "No,thanks." to "No. thanks",
  "I’ll be there, at 1.25." to "I'll be there at 1.25,"
)

fun main() {
  check(GtaMatch.punctuationDistance("Try it, now.","Try it. now,")==2)
  check(GtaMatch.punctuationDistance("Wait...","Wait,")==Int.MAX_VALUE)
  check(GtaMatch.punctuationDistance("Wait?","Wait,")==Int.MAX_VALUE)
  val ctx=TranslationCacheContext(engine="package")
  val cache=SmartTranslationCache()
  fun key(text:String)=GtaMatch.packageKey(cleanOcr(text))
  for ((a,b) in variants) {
    check(key(a)==key(b) && LiveReading.equivalent(a,b)) { b }
    check(SmartTextMatcher.canonicalKey(a)==SmartTextMatcher.canonicalKey(b))
    cache.put(ctx,a,"İlk karşılık")
    check(cache.lookup(ctx,b)=="İlk karşılık") { b }
  }
  for ((a,b) in listOf("Pay 1.25." to "Pay 125.", "Send 1,000" to "Send 1000", "Wait." to "Wait?",
    "Turn left." to "Turn right.", "Run now." to "Run, not now.", "Call 10." to "Call 11.")) {
    check(key(a)!=key(b) && !LiveReading.equivalent(a,b)) { b }
  }
  val f=OcrFrame(ByteArray(720*480) { if (it%7<3) 24 else 215.toByte() },720,480)
  val live=LiveReading()
  val phone=SmartPhoneTracker(stableChat=true)
  val lock=PhoneReadingLock()
  val caption=LiveReading()
  val tracker=SubtitleTracker(200)
  val smart=SmartSubtitleTracker(200)
  val panel=FrameRect(.31,.1,.26,.72)
  var last=emptyList<OverlayBox>()
  var calls=0
  var displays=0
  var classic=0
  var intelligent=0
  var prior:SubtitleCaption?=null
  for (i in 0..300) {
    val now=1L+200L*i
    val rows=variants.mapIndexed { n,(a,b) ->
      DetectedText(if (i%2==0) a else b,FrameRect(.08,.08+n*.17,.82,.10))
    }
    val src=caption.caption(f,rows[2].rect,rows[2].text,now,1500)
    if (tracker.observe(src,now,true)) classic++
    if (smart.observe(src,now,true)) intelligent++
    val next=SubtitleCaption.select(prior,src,"Bir kez",now,now,1500,500)
    check(next!=null && (prior==null || prior===next))
    prior=next
    phone.observe(null,live.phone(f,null,rows),now)
    calls+=phone.translationRequests().size
    phone.applyCachedTranslations { "TR $it" }
    val boxes=lock.place(panel,phone.visible().map { OverlayBox(it.id,it.translated!!,it.rect,0) },now)
    if (last!=boxes) displays++
    last=boxes
    check(last.size==5 && displays==1 && calls==5 && classic==1 && intelligent==1) {
      "scan=$i boxes=${last.size} draws=$displays calls=$calls captions=$classic/$intelligent"
    }
  }
  println("35 simulated 60s punctuation jitter: subtitles=1 per system, phone=5, repeat requests=0, redundant updates=0")
}
