import expo.modules.ps5translator.core.*
import kotlin.math.abs
import kotlin.math.roundToInt

// Synthetic cases and sparse luma readings from ten screenshots. No device OCR.
private fun fullFrame(x0: Int, count: Int, reverse: Boolean = false): ScreenChat.Result? {
  val bytes = ByteArray(1280*720) { 111 }
  val rows=mutableListOf<OcrLine>()
  val light = if(reverse) 39 else 219
  for (y in 101..615) for (x in x0 until x0+248) bytes[y*1280+x]=light.toByte()
  for (i in 0 until count) {
    val y0=172+78*i
    val x=x0+if(i%2==0) 15 else 65
    for (y in y0-9..y0+30) for (xx in x-6 until x+159) {
      val ink=y in y0 until y0+16 && xx in x until x+144 && xx%5==0
      bytes[y*1280+xx]=(if(ink) 15 else 147).toByte()
    }
    rows.add(OcrLine(listOf("Meet me tonight.","Where are you?","Almost there.","Wait for me.","I'm outside.")[i],
      FrameRect(x/1280.0,y0/720.0,144/1280.0,16/720.0),i))
  }
  rows.add(OcrLine("Return to the garage.",FrameRect(.32,.91,.36,.04),99))
  return ScreenChat.separate(OcrFrame(bytes,1280,720),rows,null,null)
}

private fun plate(frame: OcrFrame, x: Int, y: Int, w: Int, h: Int, angle: Double, bg: Int, serial: String, panel: Boolean): Boolean {
  val ink=if(bg<120) 232 else 20
  for (j in -2*h..2*h) for (i in -w..w) {
    val dy=j-(i*angle).roundToInt()
    val shade=when {
      abs(dy)<h/2 && abs(i)<w/2 && (i+w)%7<4 -> ink
      panel && abs(dy)<=h && abs(i)<=w/2+h -> bg
      else -> 116
    }
    frame.nv21[(y+j)*1280+x+i]=shade.toByte()
  }
  return VehiclePlate.reject(serial,FrameRect((x-w/2)/1280.0,(y-h/2)/720.0,w/1280.0,h/720.0),frame)
}

// Probe coordinates are unsigned byte pairs offset by 128 from the
// annotated center. Only measured Y samples are used, with a proxy serial.
// 1..99 development, 100..999 additional frames, >=1000 background controls.
private fun measuredPlates() {
  val positions = mutableMapOf<Int,List<Int>>()
  val totals = IntArray(3)
  val matches = IntArray(3)
  for (line in java.io.File("tests/native/plate-probes.txt").readLines()) {
    val fields = line.split(" ")
    if (fields.first()=="probes") {
      positions[fields[1].toInt()] = fields[2].chunked(4).map { it.toInt(16) }
      continue
    }
    val nums = fields.take(8).map { it.toInt() }
    val group = when { nums[0]>=1000 -> 2; nums[0]>=100 -> 1; else -> 0 }
    val width=nums[1]; val height=nums[2]; val x=nums[3]; val y=nums[4]
    val w=nums[5]; val h=nums[6]
    val samples = fields.last().chunked(2)
    val coords = positions.getValue(nums[7])
    check(samples.size==coords.size)
    val pixels = ByteArray(width*height) { 127 }
    for ((j,coord) in coords.withIndex()) {
      pixels[(y+(coord and 255)-128)*width+x+(coord shr 8)-128]=samples[j].toInt(16).toByte()
    }
    val rect=FrameRect((x-w*.5)/width,(y-h*.5)/height,w.toDouble()/width,h.toDouble()/height)
    val frame=OcrFrame(pixels,width,height)
    totals[group]++
    if (VehiclePlate.reject("HRP R89",rect,frame)) matches[group]++
    for (label in listOf("GATE 24","Exit 51","LEVEL42","M7","Wait for me!"))
      check(!VehiclePlate.reject(label,rect,frame))
  }
  println("28: measured luma matching ${matches.toList()} / ${totals.toList()} (development, additional, background)")
  check(totals.toList()==listOf(5,5,30) && matches[0]==5 && matches[1]>=3 && matches[2]==0)
}

fun main() {
  measuredPlates()
  var writes=0
  val attempt=TranslationAttempt()
  attempt.onSend={ writes++ }
  attempt.sentBody(17)
  attempt.sentBody(18)
  check(writes==1 && attempt.characters==17 && attempt.sent)
  val cache=SmartTranslationCache()
  val ctx=TranslationCacheContext()
  val guards=listOf("You got this!" to "You got this?", "Shoot the driver." to "Shoot the diver.",
    "Turn left now." to "Turn right now.", "Bring 20 dollars." to "Bring 21 dollars.",
    "I will go." to "I will not go.", "Jason: Take cover!" to "Mason: Take cover!",
    "Do not leave." to "Do leave.", "Take the river." to "Take the driver.")
  for ((a,b) in guards) {
    cache.put(ctx,a,"Önceki sonuç")
    check(cache.lookup(ctx,b)==null) { "$a / $b" }
  }
  val tracker=SmartPhoneTracker(stableChat=true)
  val first=DetectedText("You got this!",FrameRect(.1,.1,.5,.05))
  tracker.observe(null,listOf(first),0)
  tracker.applyCachedTranslations { "Bunu başaracaksın!" }
  tracker.observe(null,listOf(first.copy(text="You got this?")),500)
  check(tracker.translationRequests().single().first=="You got this?")
  check(!GtaMatch.learnable("Mi|k###...", "Süt"))
  check(!GtaMatch.learnable("S0me n0ise", "Gürültü"))
  val gate=GtaPhoneGate()
  val good=GtaPhoneDetector.Hit(FrameRect(.43,.16,.19,.67),true,true,true,true,95)
  val outline=good.copy(status=false,bubbles=false)
  repeat(20) { gate.observe(outline,it*33L) }
  check(gate.screen==null)
  var t=1000L
  repeat(50) { opening ->
    repeat(8) { j ->
      val h=when(opening%3) {
        0 -> if (j%3==2) outline else good
        1 -> outline.copy(content=true)
        else -> good
      }
      if(gate.due(t)) gate.observe(h,t)
      t+=33
    }
    check(gate.screen!=null)
    repeat(4) { gate.observe(outline,t); t+=33 }
    repeat(3) { gate.observe(null,t); t+=33 }
    check(gate.screen!=null)
    repeat(9) { gate.observe(null,t); t+=33 }
    check(gate.screen==null)
  }
  // Small, stable edit, compression jitter, and a settled page-sized scroll.
  val crop=SmartPhoneTracker(stableChat=true)
  fun sample(kind:Int) = PhoneSignature.sample(230,458) { x,y ->
    when {
      kind==1 && x in 76..87 && y in 200..207 -> 35
      kind==2 && x>=76 && y>=200 -> 35
      kind==3 -> 181
      else -> 185
    }
  }
  val initial=checkNotNull(crop.inspect(sample(0),0,true))
  crop.observe(initial,listOf(first),0)
  check(crop.inspect(sample(3),200,true)==null)
  check(crop.inspect(sample(1),400,true)==null)
  val small=checkNotNull(crop.inspect(sample(1),600,true))
  crop.observe(small,listOf(first),600)
  check(crop.inspect(sample(2),800,true)==null)
  check(crop.inspect(sample(2),1000,true)?.full==true)
  val fragment=OcrLine("M7.", FrameRect(.12,.347,.09,.04),1)
  val beforeFragment=OcrLine("You do not want to mess with", FrameRect(.12,.294,.73,.04),1)
  check(SmartOcr.chatRows(listOf(beforeFragment,fragment)).single().text.endsWith("with M7."))
  check(SmartOcr.chatRows(listOf(fragment)).isEmpty() && SmartOcr.group(listOf(fragment)).isEmpty())
  val truncated=FrameRect(.53,.14,.194,.366)
  val tail=List(5) { i -> OcrLine("Important message number $i",FrameRect(.56,.34+.061*i,.134,.034),i/2) }
  val fixed=ScreenChat.separate(OcrFrame(ByteArray(1280*720),1280,720),tail,truncated,null)
  check(fixed!=null && fixed.others.isEmpty() && fixed.panel.bottom>tail.last().rect.bottom)
  val messages=mutableListOf<String>()
  for (x in listOf(680,130)) for (reverse in listOf(false,true)) for (n in listOf(1,5)) {
    val scene=checkNotNull(fullFrame(x,n,reverse)) {"missing panel $x $n"}
    check(scene.others.single().group==99 && scene.messages.size==n)
    val track=SmartPhoneTracker(stableChat=true)
    val ram=SmartTranslationCache()
    var requests=0
    var changes=0
    var before=emptyList<OverlayBox>()
    repeat(121) { tick ->
      track.observe(null,scene.messages,tick*500L,{ram.lookup(ctx,it)})
      for ((s,_) in track.translationRequests()) { requests++; ram.put(ctx,s,"Mesaj $requests") }
      track.applyCachedTranslations {ram.lookup(ctx,it)}
      val boxes=track.visible().map {
        val r=ScreenChat.anchor(scene.panel,it.rect)
        val side=ScreenChat.beside(scene.panel,it.rect)
        check(side.overlap(scene.panel)==0.0 && side.y==r.y)
        check(abs(r.y-(172+(it.id-1)*78)/720.0)<.022)
        OverlayBox(it.id,checkNotNull(it.translated),r,PhoneScreen.LEASE_MS,it.bubble)
      }
      if(boxes!=before) changes++
      before=boxes
    }
    check(requests==n && changes==1)
    if(n==5 && !reverse) messages.add(OverlayMessage(1280,720,before,phone=true).encode())
  }
  System.getenv("FALLBACK_FIXTURE")?.let { java.io.File(it).writeText(messages.joinToString(",","[","]")) }
  // Three rows and an independent subtitle, based on the 11.5 s recording.
  val panel=FrameRect(.47414,.19157,.17026,.59138)
  val tops=listOf(.52874,.60728,.70498)
  val body=listOf("O evi hurdaya çıkarmak zorunda kalacağıma inanamıyorum. Luciaaa!?!?!?",
    "Uzak dur Mami! M7'ye bulaşmak istemezsin.","Mami, burası yıkılmaya mahkum. Kimse burada yaşamak istemez.")
  val local=body.mapIndexed { i,str -> OverlayBox(i+1L,str,FrameRect(.1,(tops[i]-panel.y)/panel.h,.7,.07),14000) }
  val placed=ScreenChat.mixed(panel,local)
  check(placed.map { it.rect.x<panel.x }==listOf(true,false,true))
  for((i,b) in placed.withIndex()) check(b.rect.overlap(panel)==0.0 && abs(b.rect.y-tops[i])<.0001)
  val hud=TvOverlayLayout.arrange(listOf(OverlayBox(100,"Ne kadar yer kaplıyor!",FrameRect(.35,.80,.15,.02),14000)),retainUnplaced=true)
  System.getenv("FALLBACK_FIXTURE")?.let { java.io.File(it+".mixed").writeText(OverlayMessage(1280,720,placed+hud).encode()) }
  val frame=OcrFrame(ByteArray(1280*720),1280,720)
  check(ScreenChat.separate(frame,listOf(OcrLine("Garage door",FrameRect(.4,.52,.18,.02),0)),null,null)==null)
  var plates=0; var caught=0; var controls=0; var falseDrops=0
  val times=mutableListOf<Long>()
  repeat(8) { pass ->
    for (width in listOf(42,64,86,112)) for (angle in listOf(-.06,-.03,.0,.03,.06))
      for (bg in listOf(38,199,234)) for (x in listOf(355,575,705,910)) {
        val h=width/4
        val y=386+pass*9
        val code=if(width<65) "A14RT9" else "21LUC845"
        if(plate(frame,x,y,width,h,angle,bg,code,true)) caught++
        plates++
        val rect=FrameRect((x-width/2)/1280.0,(y-h/2)/720.0,width/1280.0,h/720.0)
        val start=System.nanoTime()
        VehiclePlate.reject(code,rect,frame)
        times.add(System.nanoTime()-start)
        for (text in listOf("Wait for me!", "GATE 24","ROOM 145","M7","Return to base","Take exit 51","LEVEL42","GPS 144")) {
          controls++
          if(VehiclePlate.reject(text,rect,frame)) falseDrops++
        }
        controls++
        if(plate(frame,x,y,width,h,angle,bg,code,false)) falseDrops++
      }
  }
  println("28: 50 reopen cycles, 8 independent fallback scenes, 60 s stable per scene, semantic guards ${guards.size}")
  println("28: plates $caught/$plates controls false rejects $falseDrops/$controls p95 ns ${times.sorted()[times.size*95/100]}")
  check(caught>=plates*.90 && falseDrops==0)
}
