import expo.modules.ps5translator.core.*

private val readings = listOf(
  listOf("Fifteen percent2When we got the most dangerous jobs on the crew?",
    "Fifteen percent? Whenwe got the most dangerous jobs on the crew?",
    "Fifteen percent? When we got the most dangerous jobs on the crew?"),
  listOf("Oh really? Who told you that? Mami, comne on. Dumb muscle.",
    "Oh really? Who told you that? Mami, come on. Dumb muscle.",
    "Oh really? Who told you that? Mami, come on. Dumb muscle."),
  listOf("You'll get an advance as soon as the job's done. Ten percent completion fee.",
    "You'll get an advanceias soon as the jobs done Ten percent completion fee.",
    "You'll get an advance as soon as the job's done, Ten percent completion fee."),
  listOf("Obviously I can't give it all at once.","Obviously I cant give it all at once."),
  listOf("Your cut, for the both of you, maybe I'll give you fifteen percent.",
    "Your cut, for the both of you, maybe l'll give you fifteen percent.")
)
private val rect=FrameRect(.18,.31,.62,.20)
private fun frame() = OcrFrame(ByteArray(720*480) { if (it%7<3) 24 else 215.toByte() },720,480)
private fun captions() {
  val f=frame()
  for (smart in listOf(true,false)) {
    var previous=0
    var accepted=0
    for (v in readings) {
      val a=SmartSubtitleTracker(200)
      val b=SubtitleTracker(200)
      val baselineA=SmartSubtitleTracker(200)
      val baselineB=SubtitleTracker(200)
      val live=LiveReading()
      var shown: SubtitleCaption?=null
      var count=0
      repeat(600) { i ->
        val now=i*100L+1
        val s=v[i%v.size]
        if (if(smart) baselineA.observe(s,now,true) else baselineB.observe(s,now,true)) previous++
        val raw=live.caption(f,rect,s,now,1500)
        val fresh=if(smart) a.observe(raw,now,true) else b.observe(raw,now,true)
        if(fresh) count++
        check(raw==v.first()) { "Variation $i $raw" }
        val box=SubtitleCaption.select(shown,raw,"Türkçe $count",now,now,1500,500)
        check(box!=null && (shown==null || shown===box))
        shown=box
      }
      check(count==1)
      accepted+=count
      val replacement="Pull over on the right!"
      val raw=live.caption(f,rect,replacement,60001,1500)
      check(raw==replacement && (if(smart) a.observe(raw,60001,true) else b.observe(raw,60001,true)))
    }
    println("34 captions smart=$smart 5 x 60s without live filter=$previous with=$accepted first-read replacements=5")
  }
  for ((a,b) in listOf("Drive on the left." to "Drive on the right.",
    "There are 15 people." to "There are 16 people.",
    "Keep going to the house." to "Keep going to the hotel.",
    "Keep going to the house." to "Keep going to the house?",
    "Check in at the bank." to "Check out at the bank.",
    "Well, we need a new car." to "We'll, we need a new car.",
    "I can leave at any time." to "I can't leave at any time.",
    "Eva: Keep the car." to "Eve: Keep the car.")) {
    check(!LiveReading.equivalent(a,b)) { b }
    val live=LiveReading()
    live.caption(f,rect,a,0,1200)
    val fresh=OcrFrame(ByteArray(720*480){40},720,480)
    check(live.caption(fresh,rect,b,100,1200)==b)
  }
  check(LiveReading.navigation("1,12 km",FrameRect(.02,.89,.10,.023)))
  check(!LiveReading.navigation("Drive 1.12 km",FrameRect(.02,.89,.10,.023)))
}

private fun messages(cropped:Boolean) {
  val f=frame()
  val p=if(cropped) null else FrameRect(.31,.1,.26,.72)
  val phone=SmartPhoneTracker(stableChat=true)
  val live=LiveReading()
  val lock=PhoneReadingLock()
  val initial=readings.mapIndexed { i,v -> DetectedText(v.first(),FrameRect(.08,.08+i*.17,.82,.10)) }
  var count=0
  var published=0
  var last=emptyList<OverlayBox>()
  fun process(input:List<DetectedText>,now:Long) {
    val stable=live.phone(f,p,input)
    phone.observe(null,stable,now)
    count+=phone.translationRequests().size
    phone.applyCachedTranslations { "TR $it" }
    val boxes=lock.place(p ?: FrameRect(.31,.1,.26,.72),phone.visible().map {
      OverlayBox(it.id,it.translated!!,it.rect,0)
    },now)
    if (boxes!=last) published++
    last=boxes
  }
  process(initial,0)
  for(i in 1..300) {
    val seen=initial.mapIndexed { n,b ->
      val v=readings[n]
      b.copy(text=v[i%v.size],rect=b.rect.copy(x=b.rect.x+.003*(i%3)))
    }.toMutableList()
    if(i%4<=1) seen.removeAt(3)
    if(i%7==0) seen[2]=seen[2].copy(text="Ten percent completion fee.")
    if(i%9==0) seen.clear()
    process(seen,i*200L)
    check(count==5 && published==1 && last.size==5) { "iteration=$i requests=$count redraws=$published rows=${last.size}" }
  }
  check(live.visible(f))
  val change=initial.toMutableList()
  change[1]=change[1].copy(text="Get out of there now!")
  val region=if(p==null) change[1].rect else RemoteDialogue.project(change[1].rect,p)
  for(y in (region.y*480).toInt() until (region.bottom*480).toInt())
    for(x in (region.x*720).toInt() until (region.right*720).toInt()) f.nv21[y*720+x]=40
  process(change,60100)
  check(count==6 && published==2 && last[1].text=="TR Get out of there now!")
  process(change.map { it.copy(rect=it.rect.copy(y=it.rect.y-.065)) },60200)
  check(count==6 && published==3)
  val memory=LiveReading()
  memory.phone(f,p,initial)
  val blank=OcrFrame(ByteArray(720*480){20},720,480)
  check(memory.phone(blank,p,emptyList()).isEmpty())
  val returned=memory.phone(f,p,initial.mapIndexed { i,b -> b.copy(text=readings[i].last()) })
  check(returned.map { it.text }==initial.map { it.text })
  f.nv21.fill(24)
  check(!live.visible(f))
  process(emptyList(),60400)
  process(emptyList(),60600)
  check(last.isEmpty())
  println("34 phone crop=$cropped 60s jitter + partial + missing: first=5 repeat=0 redraw=0 edit=1 scroll=0 extra requests, close OK")
}

private fun rescue() {
  val f=OcrFrame(ByteArray(1280*720) { 128.toByte() },1280,720)
  val lines=List(4) { OcrLine("Can you see this message?",FrameRect(.42,.22+it*.12,.15,.022),it) }
  val manual=ManualPhone()
  check(manual.recover(f,lines,false)==null)
  check(manual.recover(f,emptyList(),true)==null)
  check(manual.recover(f,lines.take(1),true)==null)
  val found=checkNotNull(manual.recover(f,lines,true))
  val gate=GtaPhoneGate()
  repeat(10) {
    gate.retainReading(1)
    check(gate.screen==null)
    gate.adopt(found,5)
    repeat(20) { i-> gate.observe(null,i*200L+155);gate.retainReading(i*200L+190) }
    check(gate.screen!=null)
    repeat(10) { i-> gate.observe(null,4200L+i*60) }
    check(gate.screen==null)
  }
  println("34 recovery: 10 stationary borderless sessions with legend, idle control, close and reopen OK")
}
private fun overhead() {
  val f=frame()
  val live=LiveReading()
  val tracker=SmartSubtitleTracker(150,2)
  val texts=List(160) { if(it%2==0) "Take the keys from apartment number $it."
    else "Do you think we should take the bus?" }
  val cache=SmartTranslationCache()
  val ctx=TranslationCacheContext()
  texts.forEach { cache.put(ctx,it,"Dairenin anahtarlarını al.") }
  for(enabled in listOf(false,true,true,false)) {
    val samples=LongArray(6000) { i ->
      val raw=texts[i%texts.size]
      val now=i+5000L
      kotlin.system.measureNanoTime {
        val source=if(enabled) live.caption(f,rect,raw,now,2000) else raw
        check(tracker.observe(source,now,true))
        check(cache.lookup(ctx,tracker.translationSource(now,2000))!=null)
      }
    }.copyOfRange(3000,6000).sorted()
    println("34 time with filter=$enabled p50_ns=${samples[1500]} p95_ns=${samples[2850]}")
  }
}

private fun smallText() {
  val f=OcrFrame(ByteArray(512*288) { 216.toByte() },512,288)
  val box=FrameRect(331.0/512,86.0/288,61.0/512,4.5/288)
  for(y in 86..89) for(x in 331..391) {
    f.nv21[y*512+x]=(if(x%10==0) 195 else 216-(x+y)%8).toByte()
  }
  val live=LiveReading()
  val row=DetectedText("No problem, see you there",box)
  check(live.phone(f,null,listOf(row))==listOf(row))
  repeat(300) {
    f.nv21[87*512+344]=(212+it%3).toByte()
    val input=if(it%2==0) listOf(row.copy(text=row.text.take(12))) else emptyList()
    check(live.phone(f,null,input)==listOf(row))
  }
  f.nv21.fill(216.toByte())
  check(!live.visible(f) && live.phone(f,null,emptyList()).isEmpty())
  println("34 low contrast: 4px, 300 incomplete or empty reads, no changes and close OK")
}

fun main() {
  smallText()
  overhead()
  captions()
  messages(true)
  messages(false)
  rescue()
}
