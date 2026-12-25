import expo.modules.ps5translator.core.*
import java.nio.ByteBuffer

// No movement, 2x the detector grid. The earpiece can occupy the one
// decoder row that the original centre-point sampling never visits.
private fun still(slot: Boolean, secondEdge: Boolean = true): ByteArray =
  ByteArray(512*288) { i ->
    val x=i%512
    val y=i/512
    when {
      slot && y==48 && x in 344..359 -> 52
      y in 58..235 && x>=308 && (!secondEdge || x<396) -> 227
      else -> 142
    }.toByte()
  }

private fun coldAndHeld() {
  val detector=GtaPhoneDetector()
  val gate=GtaPhoneGate()
  fun detect(data: ByteArray) = detector.detect(ByteBuffer.wrap(data),512,288,512,1)
  val closed=ByteArray(512*288){142.toByte()}
  val withoutSlot=still(false)
  val withSlot=still(true)
  val full=OcrFrame(withoutSlot,512,288)
  val hit=detect(withSlot)
  check(hit!=null && hit.score>=3 && detector.reason=="PHONE_PHASE") { "$hit ${detector.reason}" }
  repeat(3){gate.observeFrame(hit,33L*it,detector)}
  val panel=checkNotNull(gate.screen)
  val weak=detect(withoutSlot)
  check((weak?.score ?: 0)<3)
  val hint=checkNotNull(detector.proposal)
  val row=OcrLine("Pick me up at the station.",FrameRect(.62,.57,.13,.028),0)
  check(ScreenChat.separate(full,emptyList(),hint,null)==null)
  check(ScreenChat.separate(full,listOf(row.copy(rect=FrameRect(.2,.5,.13,.028))),hint,null)==null)
  val recovered=checkNotNull(ScreenChat.separate(full,listOf(row),hint,null))
  val cold=GtaPhoneGate()
  cold.adopt(recovered,100)
  val phone=SmartPhoneTracker(stableChat=true)
  phone.observe(null,recovered.messages,100)
  check(phone.translationRequests().size==1)
  phone.applyCachedTranslations { "Beni istasyondan al." }
  val initial=phone.visible().single()
  val pos=cold.sideAnchor(initial.rect)
  for(i in 1..400) {
    val t=100L+150L*i
    val current=detect(withoutSlot)
    gate.observeFrame(current,t,detector)
    cold.observeFrame(current,t,detector)
    check(!gate.uncertain && gate.screen==panel && !cold.uncertain && cold.screen==recovered.panel)
    if (i%30==0) phone.observe(null,recovered.messages,t)
    check(phone.translationRequests().isEmpty())
    val block=phone.visible().single()
    check(block.id==initial.id && block.translated==initial.translated && cold.sideAnchor(block.rect)==pos)
  }
  for((index,data) in listOf(still(false,false),closed).withIndex()) {
    val target=if(index==0) gate else cold
    repeat(8) { target.observeFrame(detect(data),60300+it*66L,detector) }
    check(target.screen==null)
  }
  val random=kotlin.random.Random(3179)
  repeat(24){
    val hitNoise=detect(random.nextBytes(512*288))
    check(!detector.supports(panel) && detector.proposal==null && (hitNoise?.score ?: 0)<3)
  }
  println("Stationary handset: offset sampling, OCR entry, 60s held, zero repeated requests, true close, one-edge and noise rejected")
}

private fun firstRead() {
  val tracker=SmartPhoneTracker(stableChat=true)
  val sig=PhoneSignature.sample(202,400) { _,_ -> 213 }
  val first=checkNotNull(tracker.inspect(sig,1,true))
  tracker.observe(first,emptyList(),1)
  val retry=checkNotNull(tracker.inspect(sig,201,true))
  val row=DetectedText("Open the door.",FrameRect(.1,.2,.8,.12))
  tracker.observe(retry,listOf(row),201)
  check(tracker.translationRequests().single().first==row.text)
  tracker.applyCachedTranslations { "Kapıyı aç." }
  check(tracker.inspect(sig,401,true)==null && tracker.translationRequests().isEmpty())
  val sample=OcrFrame(ByteArray(202*400*3/2),202,400)
  check(sample.enlargeForText().height==600)
  val phone=sample.enlargeForText(handset=true)
  check(phone.height==1000 && phone.width%2==0)
  val corner=FrameRect(.84,.86,.12,.03)
  check(RemoteDialogue.phoneHint("SELECT X BACK O",corner))
  check(RemoteDialogue.phoneHint("SET DESTINATION",corner))
  check(!RemoteDialogue.phoneHint("DRINK R1",corner))
  check(!RemoteDialogue.phoneHint("Back",corner.copy(x=.42)))
  println("Empty opening read retried on next 200ms probe without motion, translated once, normal scan sizing preserved")
}

fun main() {
  coldAndHeld()
  firstRead()
}
