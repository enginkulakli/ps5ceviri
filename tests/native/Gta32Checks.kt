import expo.modules.ps5translator.core.*

private fun manualBypass() {
  val f=OcrFrame(ByteArray(1280*720){132.toByte()},1280,720)
  val control=OcrLine("SELECT X BACK O", FrameRect(.84,.89,.12,.03),90)
  val bottom=OcrLine("Return to the garage.",FrameRect(.35,.88,.30,.04),91)
  val words=listOf("Meet me tonight.","Where are you?","Almost there.","Wait for me.","I'm outside.")
  for (x in listOf(.185,.435,.645)) for(n in listOf(1,5)) {
    val rows=List(n) { i->OcrLine(words[i],FrameRect(x,.21+i*.12,.14,.022),i) } + listOf(control,bottom)
    val manual=ManualPhone()
    check(ScreenChat.separate(f,rows,null,null)==null)
    val chat=checkNotNull(manual.read(f,rows,null,null))
    check(chat.messages.map{it.text}==words.take(n)) { chat.toString() }
    val tracker=SmartPhoneTracker(stableChat=true)
    tracker.observe(null,chat.messages,0)
    check(tracker.translationRequests().size==n)
    tracker.applyCachedTranslations { "Çeviri" }
    val fixed=tracker.visible().map{it.id to it.rect}
    for(i in 1..300) {
      val next=checkNotNull(manual.read(f,rows,null,chat.panel))
      check(next.panel==chat.panel)
      tracker.observe(null,next.messages,i*200L)
      check(tracker.translationRequests().isEmpty() && fixed==tracker.visible().map{it.id to it.rect})
    }
    check(manual.read(f,listOf(control,bottom),null,chat.panel)==null)
    check(!manual.miss(chat.panel,false) && manual.zoom==chat.panel)
    check(manual.miss(null,true) && manual.zoom==null)
    check(manual.read(f,rows,null,null)!=null)
  }
  println("32 manual: no outline or auto hit, 1/5 rows at left/centre/right, 60s stable, no prompts, clear and reopen")
}

private fun singleReads(smart:Boolean) {
  val classic=SubtitleTracker(300,2)
  val enhanced=SmartSubtitleTracker(300,2)
  val delivery=CaptionDelivery()
  var shown:SubtitleCaption?=null
  var old=0
  var published=0
  val words=listOf("Go","Wait","Run!","Get in the car.","Leave now!")
  for(i in 0 until 100) {
    val now=100L*i+1
    val text=words[i%words.size]
    val line=RemoteDialogue.Line(text,FrameRect(.43,.53,.14,.062),listOf(0f,.38f,.49f,.57f)[i%4])
    val lines=listOf(line)
    if(RemoteDialogue.reliable(lines,200)) old++
    val ok=RemoteDialogue.accept(lines,200)
    val changed=if(smart) enhanced.observe(text,now,ok) else classic.observe(text,now,ok)
    check(changed)
    val source=if(smart) enhanced.text else classic.text
    val pending=delivery.select(shown,source,null,now,now,2000L,700L){ null }
    check(pending===shown)
    val fresh=delivery.select(pending,source,"Çeviri $i",now,now+15,2000L,700L){ null }
    check(fresh!==shown && fresh?.source==text)
    published++
    shown=fresh
  }
  check(old==0 && published==100)
  check(!RemoteDialogue.accept(listOf(RemoteDialogue.Line("garbage",FrameRect(.43,.52,.14,.06),.1f)),200))
  println("32 first pass smart=$smart: $published/100 rapid single-read captions, earlier reliability test $old/100")
}

private fun lagging() {
  val delivery=CaptionDelivery()
  val cache=mutableMapOf<String,String>()
  var shown:SubtitleCaption?=null
  fun checkAt(source:String,t:Long,expected:String?) {
    shown=delivery.select(shown,source,cache[source],t,t,2000,700,cache::get)
    check(shown?.text==expected) { "$t $shown" }
  }
  checkAt("Go!",1,null)
  checkAt("Wait!",101,null)
  cache["Go!"]="Git!"
  checkAt("Wait!",131,"Git!")
  val first=shown
  checkAt("Wait!",160,"Git!")
  check(shown===first)
  cache["Wait!"]="Bekle!"
  checkAt("Wait!",190,"Bekle!")
  checkAt("Left",210,"Bekle!")
  cache["Right"]="Sağ"
  checkAt("Right",320,"Sağ")
  cache["Left"]="Sol"
  checkAt("Right",330,"Sağ")
  checkAt("",2500,null)
  checkAt("Discard",2700,null)
  checkAt("Current",2800,null)
  cache["Discard"]="Gecikti"
  checkAt("Current",3600,null)
  delivery.clear()
  checkAt("New scene",3601,null)
  println("32 delivery: delayed reply while next pending, instant replacement, no regression or expired reply")
}
fun main() {
  singleReads(false)
  singleReads(true)
  lagging()
  manualBypass()
}
