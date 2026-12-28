package expo.modules.ps5translator.core

import kotlin.math.abs

/** Compare with the last recognized frame, never with a rolling baseline. */
internal class PhoneReadingLock {
  private var sample: ByteArray? = null
  private var area: FrameRect? = null
  private var audit = 0L
  private var column: FrameRect? = null
  private var shown = emptyMap<Long,OverlayBox>()
  private val pending = mutableMapOf<Long,Long>()

  fun clear() {
    sample=null
    area=null
    column=null
    shown=emptyMap()
    pending.clear()
  }

  private fun pixels(f: OcrFrame, p: FrameRect): ByteArray {
    val xs=IntArray(160) { ((p.x+p.w*(.03+.94*it/160))*f.width).toInt().coerceIn(0,f.width-1) }
    val out=ByteArray(160*256)
    for (y in 0 until 256) {
      val row=((p.y+p.h*(.035+.94*y/256))*f.height).toInt().coerceIn(0,f.height-1)*f.width
      for (x in xs.indices) out[y*160+x]=f.nv21[row+xs[x]]
    }
    return out
  }

  fun remember(frame: OcrFrame, panel: FrameRect?, now: Long) {
    area=panel
    sample=panel?.let { pixels(frame,it) }
    audit=now+4000
  }

  fun unchanged(frame: OcrFrame, now: Long): Boolean {
    if (now>=audit) return false
    val before=sample ?: return false
    val after=pixels(frame,area ?: return false)
    val tiles=IntArray(20*32)
    for (i in after.indices) {
      if (abs((after[i].toInt() and 255)-(before[i].toInt() and 255))>28 &&
          ++tiles[i/1280*20+i%160/8]>=5) return false
    }
    return true
  }

  /** Work in screen coordinates. Independent OCR rectangles are not scroll events. */
  fun place(panel: FrameRect, local: List<OverlayBox>, now: Long): List<OverlayBox> {
    val previous=column
    if (previous==null || abs(previous.cx-panel.cx)>.05 || abs(previous.x-panel.x)>.035) {
      column=panel
      shown=emptyMap()
      pending.clear()
    }
    val col=column ?: panel
    val rows=local.map { it.copy(rect=ScreenChat.anchor(panel,it.rect).copy(x=col.x,w=col.w)) }
    val shifts=rows.mapNotNull { row ->
      shown[row.id]?.takeIf { it.text==row.text }?.let { row.rect.y-it.rect.y }
    }.sorted()
    val delta=shifts.getOrNull(shifts.size/2) ?: 0.0
    val scroll=abs(delta)>=(if(shifts.size==1) .032 else .022) &&
      shifts.count { abs(it-delta)<.015 } > shifts.size/2
    pending.keys.retainAll(rows.map { it.id }.toSet())
    val result=rows.mapNotNull { row ->
      val old=shown[row.id]
      if (row.text.isBlank()) {
        if (old==null || now-pending.getOrPut(row.id){now}>=900) return@mapNotNull null
      } else pending.remove(row.id)
      if (old==null) return@mapNotNull row
      val same=row.text.isBlank() || old.text==row.text
      val box=if(same) old else row
      val y=when {
        scroll -> old.rect.y+delta
        abs(row.rect.y-old.rect.y)>.075 -> row.rect.y
        else -> old.rect.y
      }
      box.copy(rect=box.rect.copy(y=y.coerceIn(0.0,1.0-box.rect.h)))
    }.sortedBy { it.id }
    shown=result.associateBy { it.id }
    return result
  }
}
