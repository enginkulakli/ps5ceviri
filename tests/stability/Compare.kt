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
  if(args[0]=="29") check(positive==24)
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
    if(args[0]=="29") check(entries==1 && exits==0 && (!fixed || moves==0))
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
}
