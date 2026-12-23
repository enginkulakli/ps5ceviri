package expo.modules.ps5translator.core

import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class Lane { LEFT, RIGHT, UNKNOWN }
internal data class Bubble(val rgb: Int, val lane: Lane = Lane.UNKNOWN, val lines: Int = 1) {
  val darkInk get() = ((rgb shr 16 and 255)*299 + (rgb shr 8 and 255)*587 + (rgb and 255)*114) > 150000
}

/** A bounded colour grid, sampled only on OCR scans. No frame is retained by the tracker. */
internal class BubbleReader(private val w: Int, private val h: Int, private val handsetCrop: Boolean = false, private val pixel: (Int,Int) -> Int) {
  private data class Hit(val line: OcrLine, val box: FrameRect, val color: Int)

  private fun near(a: Int, b: Int) = abs((a shr 16 and 255)-(b shr 16 and 255)) +
    abs((a shr 8 and 255)-(b shr 8 and 255)) + abs((a and 255)-(b and 255)) <= 39

  private fun find(line: OcrLine): Hit? {
    val r = line.rect
    val l = (r.x*w).roundToInt()
    val t = (r.y*h).roundToInt()
    val right = (r.right*w).roundToInt()-1
    val bottom = (r.bottom*h).roundToInt()-1
    val em = bottom-t+1
    if (l < 1 || t < 1 || right >= w-1 || bottom >= h-1 || em < 4 || right-l < 4) return null
    // A flat background must be present between glyphs; sample across the entire line.
    val samples = IntArray(60) { pixel(l + (right-l)*(it%12)/11, t+(bottom-t)*(it/12)/4) }
    val bg = samples.filterIndexed { i, _ -> i%4 == 0 }.maxByOrNull { c -> samples.count { near(c,it) } } ?: return null
    if (samples.count { near(it,bg) } !in 25..59) return null
    fun edge(start: Int, step: Int, limit: Int, across: Int, end: Int, horizontal: Boolean): Int? {
      var flat = false
      for (i in 0..limit) {
        val pos = start + step*i
        if (pos !in 0 until (if (horizontal) w else h)) return null
        var same = 0
        for (j in 1..11) {
          val v = across+(end-across)*j/12
          if (near(if (horizontal) pixel(pos,v) else pixel(v,pos),bg)) same++
        }
        if (same >= 9) flat = true
        if (flat && same <= 2) return pos-step
      }
      return null
    }
    val x = edge(l,-1,em*12,t,bottom,true) ?: return null
    val x2 = edge(right,1,em*12,t,bottom,true) ?: return null
    if (minOf(l-x,x2-right) > em*2 || x2-x > w * (if (handsetCrop) .94 else .70)) return null
    val y = edge(t,-1,em*9,x,x2,false) ?: return null
    val y2 = edge(bottom,1,em*9,x,x2,false) ?: return null
    if (y2-y > em*10 || y2-y > h*.31 || x2-x < em*1.4) return null
    // Reject rectangular panels and noisy scene edges without a continuous inside rim.
    var rim = 0
    for (i in 2..8) {
      val a = x+(x2-x)*i/10
      val b = y+(y2-y)*i/10
      if (near(pixel(a,y),bg)) rim++
      if (near(pixel(a,y2),bg)) rim++
      if (near(pixel(x,b),bg)) rim++
      if (near(pixel(x2,b),bg)) rim++
    }
    if (rim < 23) return null
    val pad = minOf(em/5, l-x, x2-right, t-y, y2-bottom)
    return Hit(line,FrameRect((x+pad).toDouble()/w,(y+pad).toDouble()/h,
      (x2-x+1-2*pad).toDouble()/w,(y2-y+1-2*pad).toDouble()/h),bg)
  }

  fun messages(lines: List<OcrLine>): List<DetectedText> {
    val fallback = mutableListOf<OcrLine>()
    val groups = mutableListOf<MutableList<Hit>>()
    for (line in lines.take(160)) {
      val hit = find(line)
      if (hit == null) { fallback.add(line); continue }
      val group = groups.firstOrNull {
        val a = it.first()
        a.box.overlap(hit.box) > .85 && near(a.color,hit.color) &&
          abs(a.box.w-hit.box.w) < .025 && abs(a.box.h-hit.box.h) < .025
      }
      if (group == null) groups.add(mutableListOf(hit)) else group.add(hit)
    }
    if (groups.isEmpty()) return if (handsetCrop) SmartOcr.chatRows(lines) else SmartOcr.group(lines)
    // Recover short lines whose glyphs hid the background.
    fallback.removeAll { line ->
      val owner = groups.singleOrNull { it.first().box.overlap(line.rect) > .94 } ?: return@removeAll false
      owner.add(owner.first().copy(line=line))
      true
    }
    val boxes = groups.map { it.first().box }
    val center = (boxes.minOf { it.x } + boxes.maxOf { it.right })/2
    val result = groups.mapNotNull { hits ->
      val first = hits.first()
      val box = first.box
      val ordered = hits.sortedWith(compareBy({ it.line.rect.y }, { it.line.rect.x }))
      val text = cleanOcr(ordered.joinToString("\n") { it.line.text })
      if (text.count(Char::isLetter)<2) return@mapNotNull null
      val lane = when {
        box.cx < center-.008 -> Lane.LEFT
        box.cx > center+.008 -> Lane.RIGHT
        else -> Lane.UNKNOWN
      }
      DetectedText(text.take(420), box, Bubble(first.color and 0xffffff, lane, ordered.size.coerceIn(1,20)))
    }
    return (result + (if (handsetCrop) SmartOcr.chatRows(fallback) else SmartOcr.group(fallback))).sortedBy { it.rect.y }.take(48)
  }
}
