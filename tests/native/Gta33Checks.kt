import expo.modules.ps5translator.core.*
import kotlin.math.abs

fun main() {
  val lock=PhoneReadingLock()
  val panel=FrameRect(.40,.12,.20,.76)
  val rows=List(5) { OverlayBox(it+1L,"Mesaj $it",FrameRect(.12,.15+it*.14,.65,.08),0) }
  val first=lock.place(panel,rows,0)
  check(first.size==5)
  val frame=OcrFrame(ByteArray(1280*720){110},1280,720)
  lock.remember(frame,panel,0)
  var rawChanges=0
  var prev=first
  for (i in 1..300) {
    val now=i*200L
    val d=if(i%2==0) .012 else -.012
    val p=panel.copy(x=panel.x+d,y=panel.y+d,w=panel.w+d/2,h=panel.h-d)
    val noisy=rows.map { it.copy(rect=it.rect.copy(y=it.rect.y+d/2,h=it.rect.h+d)) }
    val raw=noisy.map { it.copy(rect=ScreenChat.anchor(p,it.rect)) }
    if(raw!=prev) rawChanges++
    prev=raw
    check(lock.place(p,noisy,now)==first)
    frame.nv21[360*1280+640]=if(i%2==0) 100 else 120
    if(now%4000==0L) lock.remember(frame,panel,now)
    check(lock.unchanged(frame,now))
  }
  check(rawChanges==300)
  for(y in 350..365) for(x in 630..650) frame.nv21[y*1280+x]=0
  check(!lock.unchanged(frame,60001))
  val waiting=rows.mapIndexed { i,b -> if(i==2) b.copy(text="") else b }
  check(lock.place(panel,waiting,60002)==first)
  val edited=rows.mapIndexed { i,b -> if(i==2) b.copy(text="Yeni") else b }
  val next=lock.place(panel,edited,60003)
  check(next.zip(first).count { it.first!=it.second }==1 && next[2].text=="Yeni")
  val moved=lock.place(panel,edited.map { it.copy(rect=it.rect.copy(y=it.rect.y-.08)) },60004)
  check(moved.size==5 && moved.zip(next).all { (a,b) ->
    a.text==b.text && abs(a.rect.y-b.rect.y+.08*panel.h)<.00001
  })
  repeat(10) {
    lock.clear()
    check(!lock.unchanged(frame,0))
    check(lock.place(panel,rows,0)==first)
    check(lock.place(panel,emptyList(),1).isEmpty())
  }
  println("33 reading: 60s simulated panel jitter, raw changes=$rawChanges locked=0, edit=1, scroll=5, resets=10")
}
