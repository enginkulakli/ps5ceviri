package expo.modules.ps5translator.core

import kotlin.math.abs

/**
 * One active observation per visible row, before the cache, SQL and request queue.
 * Reuse the first source only within a continuous appearance. Never make a fuzzy
 * archive key or overwrite an archived translation with a later OCR spelling.
 */
internal class LiveReading {
  private data class Row(val input: DetectedText, val ink: Ink?)
  private var rows = emptyList<Row>()
  private var lastAt = 0L
  // Preserve the original spelling when a row scrolls out and back.
  private val chatSources = object : LinkedHashMap<String,String>(64,.75f,true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String,String>?) = size>64
  }

  fun clear() { rows = emptyList(); lastAt = 0L; chatSources.clear() }

  fun visible(frame: OcrFrame) = rows.any { it.ink?.matches(frame) == true }

  fun caption(frame: OcrFrame, box: FrameRect, text: String, now: Long, ttl: Long): String {
    val old = rows.singleOrNull()
    if (old != null && now-lastAt < ttl) {
      val input = old.input
      val same = text == input.text || (box.overlap(input.rect) > .52 &&
        (equivalent(input.text,text) ||
          (fits(box,input.rect) && old.ink?.matches(frame)==true && fragment(input.text,text))))
      if (same) {
        lastAt=now
        return input.text
      }
    }
    lastAt=now
    // The text matcher will always evaluate a number change directly.
    // Sample only long dialogue likely to be split by the recognizer.
    val ink=if (text.length>=18 && text.none(Char::isDigit)) Ink.capture(frame,box,3000) else null
    rows=listOf(Row(DetectedText(text,box),ink))
    return text
  }

  fun screen(incoming: List<DetectedText>): List<DetectedText> {
    val result=incoming.map { item ->
      val old=rows.firstOrNull { it.input.rect.overlap(item.rect)>.72 &&
        it.input.rect.distance(item.rect)<.016 && equivalent(it.input.text,item.text) }
      old?.input ?: item
    }
    rows=result.take(24).map { Row(it,null) }
    return result
  }

  /** Local coordinates are always those of the OCR frame's phone panel. */
  fun phone(frame: OcrFrame, panel: FrameRect?, incoming: List<DetectedText>): List<DetectedText> {
    fun absolute(rect: FrameRect) = if (panel==null) rect else RemoteDialogue.project(rect,panel)
    val rest=incoming.take(24).toMutableList()
    val next=mutableListOf<Row>()
    for (old in rows) {
      val original=old.input
      val nearby=rest.filter { it.rect.overlap(original.rect)>.50 }
      val one=nearby.singleOrNull()
      // Prefer text on scroll. Preserve the new coordinates, original source and paint.
      if (one != null && equivalent(original.text,one.text)) {
        rest.remove(one)
        val sameSlot=abs(original.rect.y-one.rect.y)<.012 && abs(original.rect.cx-one.rect.cx)<.025
        val item=if(sameSlot) original else original.copy(rect=one.rect)
        val ink=if (sameSlot && old.ink?.matches(frame)==true) old.ink
          else Ink.capture(frame,absolute(item.rect))
        next.add(Row(item,ink))
        continue
      }
      // ML Kit may split a paragraph, read only one line, or skip the entire
      // bubble. Require real unchanged strokes in its original pixel rectangle.
      if (old.ink?.matches(frame)!=true || nearby.any { !fits(it.rect,original.rect) }) continue
      if (nearby.isNotEmpty() && !fragment(original.text,
          nearby.sortedBy { it.rect.y }.joinToString(" ") { it.text })) continue
      if (rest.any { it !in nearby && equivalent(original.text,it.text) }) continue
      rest.removeAll(nearby.toSet())
      next.add(old)
    }
    for (item in rest) {
      val k=key(item.text)
      val known=chatSources[k]?.takeIf { equivalent(it,item.text) }
      val row=if (known==null) item else item.copy(text=known)
      chatSources[k]=row.text
      next.add(Row(row,Ink.capture(frame,absolute(row.rect))))
    }
    rows=next.sortedBy { it.input.rect.y }.take(24)
    return rows.map { it.input }
  }

  companion object {
    private val joinedQuestion=Regex("""(?<=[a-z])2(?=[A-Z][a-z])""")
    private val speaker=Regex("""^([a-zA-Z][a-zA-Z .'-]{0,22}):\s""")
    private val possessive=Regex("""(?<=[a-z])['’](?=s\b|t\b)""")
    private val separators=Regex("""[\s,.!…“”"]+""")
    private val doubled=Regex("""(?<=[a-z])(?:nn|mn|rn)(?=[a-z])""")
    private val leadingI=Regex("""\bl(?='(?:m|ve|ll|d)\b)""")
    private val distance=Regex("""\d{1,3}(?:[.,]\d{1,2})?\s*(?:km|mi|m|ft)""",RegexOption.IGNORE_CASE)

    fun navigation(text: String, screen: FrameRect) =
      screen.cx < .30 && screen.cy > .60 && screen.w < .16 && distance.matches(text.trim())

    private fun fits(r: FrameRect, old: FrameRect) = r.x>=old.x-.025 && r.right<=old.right+.025 &&
      r.y>=old.y-.018 && r.bottom<=old.bottom+.018

    private fun key(raw: String): String {
      val s=joinedQuestion.replace(raw,"?").lowercase()
      if (s.any(Char::isDigit)) return GtaMatch.packageKey(cleanOcr(s))
      return separators.replace(possessive.replace(leadingI.replace(doubled.replace(s,"m"),"i"),""),"")
    }

    // Restricted to the same live position. No general edit-distance fallback
    // for numbers, polarity, names, directional words or short commands.
    fun equivalent(a: String, b: String): Boolean {
      if (a==b) return true
      if ('.' in a || ',' in a || '.' in b || ',' in b) {
        val first=GtaMatch.packageKey(cleanOcr(a))
        if (first.isNotEmpty() && first==GtaMatch.packageKey(cleanOcr(b))) return true
      }
      if (minOf(a.length,b.length)<15 || abs(a.length-b.length)>10) return false
      if ((a.any(Char::isDigit) || b.any(Char::isDigit)) && !joinedQuestion.containsMatchIn(a) &&
          !joinedQuestion.containsMatchIn(b)) return false
      if (speaker.find(a)?.value != speaker.find(b)?.value) return false
      val x=key(a)
      val y=key(b)
      if (x==y) return true
      if (x.any(Char::isDigit) || y.any(Char::isDigit) || minOf(x.length,y.length)<36) return false
      // A thin stray stroke at a lost space, e.g. "wordias" for "word as".
      if (abs(x.length-y.length)!=1) return false
      val long=if(x.length>y.length) x else y
      val short=if(x.length>y.length) y else x
      val i=long.commonPrefixWith(short).length
      if (i !in 3..short.length-3 || long[i] !in "il" || long.removeRange(i,i+1)!=short) return false
      val clean=if(x.length>y.length) b else a
      val noisy=if(x.length>y.length) a else b
      return clean.indices.any { clean[it].isWhitespace() && key(clean.take(it)).length==i } &&
        noisy.indices.none { noisy[it].isWhitespace() && key(noisy.take(it)).length in i..i+1 }
    }

    private fun fragment(old: String, read: String): Boolean {
      val a=key(old)
      val b=key(read)
      if (b.length<5 || a.length<12) return false
      if (a.contains(b)) return true
      if (a.filter(Char::isDigit)!=b.filter(Char::isDigit)) return false
      val window=minOf(a.length,b.length)/3
      return window>=5 && a.take(window)==b.take(window) && a.takeLast(window)==b.takeLast(window)
    }
  }

  // Store sparse luminance samples only inside the OCR box. Compare to the
  // original, never a rolling average. Flat surfaces cannot prove visibility.
  private class Ink(val width: Int,val height: Int,val x: Int,val y: Int,val w: Int,
                    val h: Int,val step: Int,val samples: ByteArray,val tolerance: Int,val edgeFloor: Int) {
    fun matches(f: OcrFrame): Boolean {
      if (f.width!=width || f.height!=height) return false
      var i=0
      var different=0
      val limit=maxOf(2,samples.size/80)
      var edges=0
      for (j in y until y+h step step) {
        var local=0
        var prev=-1
        for(k in x until x+w step step) {
          val v=f.nv21[j*width+k].toInt() and 255
          if (prev>=0 && abs(v-prev)>4) edges++
          prev=v
          if (abs(v-(samples[i++].toInt() and 255))>tolerance) {
            if (++different>limit || ++local>=5) return false
          }
          if ((k-x)%(step*12)==step*11) local=0
        }
      }
      return edges>=edgeFloor
    }

    companion object {
      fun capture(f: OcrFrame, r: FrameRect, maxSamples: Int = 12000): Ink? {
        val x=(r.x*f.width).toInt().coerceIn(0,f.width)
        val y=(r.y*f.height).toInt().coerceIn(0,f.height)
        val w=(r.w*f.width).toInt().coerceAtMost(f.width-x)
        val h=(r.h*f.height).toInt().coerceAtMost(f.height-y)
        if (w<8 || h<3) return null
        var step=1
        while (w*h>maxSamples*step*step) step++
        val data=ByteArray(((w+step-1)/step)*((h+step-1)/step))
        var i=0
        var edges=0
        var bold=0
        var low=255
        var high=0
        for (j in y until y+h step step) {
          var prev=-1
          for(k in x until x+w step step) {
            val v=f.nv21[j*f.width+k]
            data[i++]=v
            val n=v.toInt() and 255
            low=minOf(low,n)
            high=maxOf(high,n)
            if (prev>=0) {
              val delta=abs(n-prev)
              if (delta>4) edges++
              if (delta>48) bold++
            }
            prev=n
          }
        }
        // Small strokes in the recorded phone crops can be four pixels tall.
        // Accept faint structure only with a correspondingly tight comparison.
        if (high-low<18 || edges<maxOf(12,data.size/90)) return null
        val tolerance=if (bold>=maxOf(12,data.size/90)) 32 else ((high-low)/4).coerceIn(5,14)
        return Ink(f.width,f.height,x,y,w,h,step,data,tolerance,maxOf(5,edges/3))
      }
    }
  }
}
