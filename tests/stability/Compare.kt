import expo.modules.ps5translator.core.*
import java.nio.ByteBuffer
import kotlin.system.measureNanoTime

// Compile this same probe twice with the original production sources. The
// translation engine is a deterministic fixture. No API keys or paid traffic.
private fun light(x: Int, y: Int, home: Boolean): ByteBuffer {
  val data=ByteBuffer.allocate(256*144)
  for(j in 0 until 144) for(i in 0 until 256) {
    val dx=i-x
    val dy=j-y
    val value=when {
      dy in 0..1 && dx in -4..3 -> 61
      dy in 0..93 && (dx == -26 || dx == 27) -> 142
      home && dy in 91..92 && dx in -2..2 -> 75
      dy in 12..58 && dy%12<2 && dx in -16..11 -> 128
      dy in 63..82 && dy%11<8 && dx in -4..19 -> 118
      dx in -25..26 && dy in 5..87 -> 225
      else -> 199
    }
    data.put(value.toByte())
  }
  data.flip()
  return data
}

private fun time(label:String, n:Int=3000, loop:(Int)->Unit) {
  repeat(n/2,loop)
  val samples=LongArray(n) { i -> measureNanoTime { loop(i) } }
  samples.sort()
  println("$label count=$n p50_ns=${samples[n/2]} p95_ns=${samples[n*95/100]}")
}

fun main(args:Array<String>) {
  val detector=GtaPhoneDetector()
  val samples=(0..23).map { light(if(it%2==0) 177 else 65,24+it%6,it%3==0) }
  val results=samples.map { detector.detect(it,256,144,256,1) }
  val positive=results.count { (it?.score ?: 0)>=3 }
  println("daylight positive $positive/24 build=${args[0]}")
  if(args[0] in setOf("29","30","31","32","33","34","35")) check(positive==24)
  // Keep the original moving-boundary case and also isolate changes in
  // contrast from changes in the supplied position. In the fixed case the
  // expected screen is calculated from the fixture's speaker and bottom bar.
  for (fixed in listOf(false,true)) {
    val gate=GtaPhoneGate()
    val anchor=if (fixed) FrameRect(149.0/256,27.0/144,58.0/256,86.0/144) else FrameRect(.58,.21,.22,.60)
    val stable=GtaPhoneDetector.Hit(anchor,true,true,true,false,95)
    var exits=0
    var entries=0
    var moves=0
    repeat(1800) { i ->
      val t=i*1000L/30
      if(gate.due(t)) {
        val old=gate.screen
        gate.observe(if(i%60 < 30) stable else results[0],t)
        if(old==null && gate.screen!=null) entries++
        else if(old!=null && gate.screen==null) exits++
        else if(old!=gate.screen) moves++
      }
    }
    println("same-text Android gate: fixed=$fixed 60s entries=$entries exits=$exits position_changes=$moves")
    if(args[0] in setOf("29","30","31","32","33","34","35")) check(entries==1 && exits==0 && (!fixed || moves==0))
  }
  val tracker=SmartPhoneTracker(stableChat=true)
  val rows=List(5){ i -> DetectedText("Get the suitcase from number ${i+1}.",FrameRect(.09,.10+.15*i,.65,.09)) }
  tracker.observe(null,rows,1)
  tracker.applyCachedTranslations { "Bavulu al." }
  time("five-row audit") { i ->
    tracker.observe(null,rows,100L+i)
    check(tracker.translationRequests().isEmpty())
  }
  val captions=SmartSubtitleTracker(150,2)
  val cue="We need to get out of here now."
  check(captions.observe(cue,1,true))
  time("stable subtitle OCR result") { i -> check(!captions.observe(cue,i+10L,true)) }
  val cache=SmartTranslationCache()
  val ctx=TranslationCacheContext()
  val texts=List(160) { "Take the keys from apartment number $it." }
  texts.forEach { cache.put(ctx,it,"Dairenin anahtarlarını al.") }
  // Changing strings exercise a different matching path. Collect both the
  // first series after a static scene and a long series after JIT warmup.
  fun replace(i:Int) {
    val source=texts[i%texts.size]
    check(captions.observe(source,i+5000L,true))
    check(cache.lookup(ctx,captions.translationSource(i+5000L,2000))!=null)
  }
  time("new subtitle to cached Turkish result",loop=::replace)
  time("sustained subtitle to cached Turkish result",30000,::replace)
  time("light phone detection",1200) { i -> detector.detect(samples[i%samples.size],256,144,256,1) }
  val blank=ByteBuffer.allocate(256*144)
  time("no phone",1200) { check(detector.detect(blank,256,144,256,1)==null) }
  checkFallback(args[0])
}

// Test full-screen recovery in isolation. The rim is visible at full
// resolution but just below the primary detector's contrast threshold.
private fun checkFallback(version:String) {
  val texts=listOf("Meet me tonight.","Where are you?","Almost there.","Wait for me.","I'm outside.")
  var found=0
  var noHint=0
  for (cx in listOf(340,890)) for(n in listOf(1,5)) {
    val pixels=ByteArray(1280*720){201.toByte()}
    val lines=mutableListOf<OcrLine>()
    for(y in 141..147) for(x in cx-18..cx+18) pixels[1280*y+x]=65
    for(i in 0 until n) {
      val x=cx-if(i%2==0)110 else 34
      val y=195+i*76
      for(j in y-7..y+31) for(k in x-5..x+150) {
        val glyph=j in y..y+15 && k in x until x+144 && k%5==0
        pixels[j*1280+k]=(if(glyph) 60 else 145).toByte()
      }
      lines.add(OcrLine(texts[i],FrameRect(x/1280.0,y/720.0,144/1280.0,16/720.0),i))
    }
    lines.add(OcrLine("Return to the garage.",FrameRect(.33,.91,.32,.04),99))
    val frame=OcrFrame(pixels,1280,720)
    check(ScreenChat.separate(frame,lines,null,null)==null) { "No rails at $cx/$n" }
    for(y in 144..595) for(dx in -2..2) {
      pixels[y*1280+cx-141+dx]=182.toByte()
      pixels[y*1280+cx+153+dx]=182.toByte()
    }
    val hit=GtaPhoneDetector().detect(ByteBuffer.wrap(pixels),1280,720,1280,1)
    if(hit==null || hit.score<3) noHint++
    val screen=ScreenChat.separate(frame,lines,null,null) ?: continue
    check(screen.messages.size==n && screen.others.single().group==99)
    val tracker=SmartPhoneTracker(stableChat=true)
    tracker.observe(null,screen.messages,0)
    check(tracker.translationRequests().size==n)
    tracker.applyCachedTranslations { "Çeviri" }
    val blocks=tracker.visible()
    val panel=screen.panel
    for (message in blocks) {
      val side=ScreenChat.beside(panel,message.rect)
      val row=ScreenChat.anchor(panel,message.rect)
      check(kotlin.math.abs(side.y-row.y)<.00001 && side.overlap(panel)==0.0)
    }
    // Promote the same confirmed panel. Reprojection must not invalidate rows.
    val gate=GtaPhoneGate()
    repeat(3){ gate.observe(GtaPhoneDetector.Hit(panel,true,true,true,false,95),33L*it) }
    check(gate.screen==panel)
    for(i in 1..120) {
      val again=checkNotNull(ScreenChat.separate(frame,lines,null,panel))
      tracker.observe(null,again.messages,500L*i)
      check(tracker.translationRequests().isEmpty())
      check(blocks.map{it.id to ScreenChat.anchor(panel,it.rect)}==
          tracker.visible().map{it.id to gate.sideAnchor(it.rect)})
    }
    found++
  }
  println("Weak rim build=$version primary below threshold=$noHint/4 independent fallback=$found/4")
  if(version in setOf("29","30","31","32","33","34","35")) check(noHint==4 && found==4)
}
