package expo.modules.ps5translator.core

import kotlin.math.abs

/** Work in video coordinates for prompts, crop coordinates for dialogue alignment. */
internal object RemoteDialogue {
  data class Line(val text: String, val box: FrameRect, val confidence: Float)

  // Button glyphs are frequently returned as O, 0, X, RI, '%' or nothing at all.
  private val prompt = Regex(
    """(?:(?:scroll|scro[l1i]{1,2}|setdestination|setdestinat[i1]on|setwaypoint|select|se[li1]ect|back|navigate|return|drink)(?:[xoa0b]|[rl][i123l]?)?){1,4}"""
  )
  private val symbols = Regex("[^a-z0-9]")

  fun isPrompt(text: String, box: FrameRect): Boolean {
    if (box.cy < .74 || box.cx < .76 || box.w > .31 || text.length > 64) return false
    val label = symbols.replace(text.lowercase(), "")
    return prompt.matches(label)
  }

  // A controller legend is a reason to check the full frame, never a
  // translation request or sufficient evidence to switch modes on its own.
  fun phoneHint(text: String, box: FrameRect): Boolean {
    if (!isPrompt(text,box)) return false
    val name = symbols.replace(text.lowercase(),"")
    return !name.startsWith("drink") && !name.startsWith("return")
  }

  fun project(box: FrameRect, crop: FrameRect) = FrameRect(crop.x+box.x*crop.w,
    crop.y+box.y*crop.h,box.w*crop.w,box.h*crop.h)

  // ML Kit can join a button prompt to the last line of a real subtitle.
  // Split only at a physical gap and only for a recognised right-hand suffix.
  fun withoutPrompt(line: Line, crop: FrameRect, words: () -> List<Line>): Line? {
    val screen = project(line.box,crop)
    if (isPrompt(line.text,screen)) return null
    if (screen.right < .81 || screen.cy < .74 || screen.w < .18) return line
    val parts = words()
    for (i in 1 until parts.size) {
      val gap = parts[i].box.x - parts[i-1].box.right
      if (gap*crop.w < maxOf(.022,screen.h)) continue
      val tail = parts.subList(i,parts.size)
      val box = tail.map { it.box }.reduce(FrameRect::union)
      if (!isPrompt(tail.joinToString(" ") { it.text },project(box,crop))) continue
      val keep = parts.take(i)
      return line.copy(text=keep.joinToString(" ") { it.text },box=keep.map { it.box }.reduce(FrameRect::union))
    }
    return line
  }

  fun select(lines: List<Line>): List<Line> {
    val anchor = lines.minByOrNull { abs(it.box.cx-.5)*3 - minOf(it.box.w,.5) }?.box ?: return emptyList()
    return lines.filter {
      abs(it.box.cx-anchor.cx) <= .20 && abs(it.box.cy-anchor.cy) <= maxOf(it.box.h,anchor.h)*2
    }.sortedWith(compareBy({ it.box.y },{ it.box.x })).take(3)
  }

  // A centre-aligned whole utterance has independent positional and textual
  // evidence. Preserve the extra observation for weak, isolated fragments.
  fun reliable(lines: List<Line>, height: Int): Boolean {
    if (lines.isEmpty() || lines.any { it.box.h*height < maxOf(8,height/24)-.001 }) return false
    if (lines.all { it.confidence >= .80f && it.box.cx in .28.. .72 }) return true
    return lines.all { it.confidence >= .60f && it.box.cx in .38.. .62 } &&
      lines.any { it.text.count(Char::isLetter)>=2 && (' ' in it.text || it.text.lastOrNull() in listOf('.','!','?')) }
  }

  // ML Kit reports 0 when line confidence is unavailable. A short, centred
  // spoken line can be the entire cue. It may never appear on a second scan.
  fun firstRead(line: Line, height: Int): Boolean {
    val r = line.box
    val confidence = line.confidence
    if (r.cx !in .31.. .69 || r.h*height < 7.0 || r.h>.40) return false
    if (confidence>0f && confidence<.30f) return false
    return line.text.count(Char::isLetter)>=2 && line.text.any(Char::isLowerCase) ||
      (line.text.count(Char::isLetter)>=2 && r.cx in .42.. .58)
  }

  fun accept(lines: List<Line>, height: Int) = reliable(lines,height) ||
    (lines.isNotEmpty() && lines.all { firstRead(it,height) })

  // Remote Play only. Preserve explicitly slower sampling and the 50 ms
  // confirmation path. A faster scan never authorises another translation.
  fun interval(configured: Long, requested: Long, recent: Boolean): Long =
    if (configured > 300) requested else minOf(requested, if (recent) 100L else 150L)
}
