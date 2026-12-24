package expo.modules.ps5translator.core

import kotlin.math.abs
import kotlin.math.roundToInt

/** Reads only existing luma; never copies a movie frame or retains one after OCR. */
private fun OcrFrame.light(x: Int, y: Int): Int =
  nv21[y.coerceIn(0,height-1)*width+x.coerceIn(0,width-1)].toInt() and 255

internal object VehiclePlate {
  private val code = Regex("[A-Z0-9]{4,9}")
  private val meaningful = Regex("(?:LEVEL|ZONE|ROAD|ROUTE|GATE|EXIT|UNIT|CODE|FLOOR|PRESS|ROOM|RANK|STAGE|SCORE|TIME|TEAM|MILE|GPS|LVL|TASK)[0-9]+")
  fun candidate(text: String): Boolean {
    if (text.length !in 4..11 || text.any { it !in 'A'..'Z' && it !in '0'..'9' && it != ' ' && it != '-' }) return false
    val s = text.replace(" ","").replace("-","")
    return code.matches(s) && !meaningful.matches(s) && (s.count(Char::isDigit) >= 2 || s.length >= 6)
  }

  // OCR bounds surround glyphs, not the plate. Check the physical surround on
  // multiple scan lines. High-contrast HUD text on scenery has no enclosing panel.
  fun reject(text: String, box: FrameRect, frame: OcrFrame, region: FrameRect? = null): Boolean {
    if (!candidate(text)) return false
    val cx = region?.let { it.x+it.w*box.cx } ?: box.cx
    val cy = region?.let { it.y+it.h*box.cy } ?: box.cy
    val w = (box.w*frame.width).roundToInt()
    val h = (box.h*frame.height).roundToInt()
    val x = (box.cx*frame.width).roundToInt()
    val y = (box.cy*frame.height).roundToInt()
    if (cx !in .15.. .85 || cy !in .37.. .91 || box.w*(region?.w ?: 1.0) !in .018.. .158 ||
        h < 5 || h > frame.height*(if (region==null) .064 else .064/region.h) ||
        w.toDouble()/h !in 1.85..6.9 || x-w/2 < 2 || y < h || y+h >= frame.height) return false
    val serial = text.any(Char::isDigit) && text.any(Char::isLetter)
    // Shaded plates often have a colored emblem and two short runs of
    // characters. Require a centered driving view and support on all four
    // sides before allowing a lower, local contrast threshold.
    if (serial && text.count(Char::isLetterOrDigit) >= 5 &&
        cx in .28.. .72 && cy in .47.. .90 && w.toDouble()/h in 2.25..6.5 &&
        x-w/2-h >= 0 && x+w/2+h < frame.width && y-h*17/10 >= 0 && y+h*17/10 < frame.height &&
        printedPanel(frame,x,y,w,h)) return true
    val top = y-h/2
    val bottom = y+h/2
    // Flat background above and below the printed code, with repeated ink strokes.
    val samples = IntArray(18) { i -> frame.light(x+(i%9-4)*w/10, if(i<9) top-1 else bottom+1) }
    samples.sort()
    val bg = samples[9]
    if (samples.count { abs(it-bg)<32 } < 12) return false
    var glyphs=0
    var vertical=0
    for (i in -6..6) {
      val xx=x+i*w/15
      if ((-2..2).any { abs(frame.light(xx,y+it*h/6)-bg)>44 }) glyphs++
      if ((6..16).any { abs(frame.light(xx,y-h*it/10)-bg)>38 } &&
          (6..16).any { abs(frame.light(xx,y+h*it/10)-bg)>38 }) vertical++
    }
    if (glyphs < 5 || vertical < 10) return false
    var bounded=0
    for (dir in listOf(-1,1)) {
      val edge=x+dir*(w/2+1)
      for (j in -2..2) {
        val yy=y+j*h/6
        if ((0..h/2).any { abs(frame.light(edge+dir*it,yy)-bg)<30 } &&
            (h/3..h*2).any { abs(frame.light(edge+dir*it,yy)-bg)>38 }) bounded++
      }
    }
    return bounded >= 8 && (serial || (bounded == 10 && vertical == 13 && cx in .32.. .68 && cy in .48.. .84)) &&
      strokes(frame,x,y,w,h,bg,0,40)
  }

  private fun printedPanel(frame: OcrFrame, x: Int, y: Int, w: Int, h: Int): Boolean {
    fun band(radius: Int) = IntArray(18) { i ->
      frame.light(x+(i%9-4)*w/10,y+(if (i<9) -radius else radius))
    }.also { it.sort() }
    val inner = band(h*7/10)
    val outside = band(h*17/10)[9]
    val sign = if (inner[9]>outside) 1 else -1
    val paper = if (sign==1) inner[12] else inner[5]
    for (dir in -1..1 step 2) {
      if ((-4..4).count { j ->
        sign*(paper-frame.light(x+j*w/10,y+dir*(h*17/10)))>=19
      } < 6) return false
      val edge = x+dir*(w/2)
      val side = IntArray(5) { j -> frame.light(edge+dir*h,y+(j-2)*h/6) }.also { it.sort() }[2]
      if (sign*(paper-side)<16 || (-2..2).count { j ->
        (0..h*7/10).any { step ->
          sign*(frame.light(edge+dir*step,y+j*h/6)-side)>=17
        }
      } < 3) return false
    }
    return strokes(frame,x,y,w,h,paper,sign,maxOf(13,abs(paper-outside)/4))
  }

  // Require repeated horizontal ink transitions on at least two scanlines.
  private fun strokes(frame: OcrFrame, x: Int, y: Int, w: Int, h: Int, paper: Int, sign: Int, threshold: Int): Boolean {
    var supported = 0
    for (j in -1..1) {
      var ink = false
      var runs = 0
      for (k in -w/2..w/2) {
        val delta = paper-frame.light(x+k,y+j*h/4)
        val next = (if (sign==0) abs(delta) else sign*delta)>threshold
        if (next && !ink) runs++
        ink = next
      }
      if (runs>=3 && ++supported>=2) return true
    }
    return false
  }
}

/** Independent full-frame OCR path. No dependency on gate state or phone coordinates. */
internal object ScreenChat {
  data class Result(val panel: FrameRect, val messages: List<DetectedText>, val others: List<OcrLine>)
  private fun inside(r: FrameRect,p: FrameRect) =
    r.cx in p.x..p.right && r.cy in p.y..p.bottom && r.w <= p.w*1.08 && r.overlap(p) >= .75

  fun separate(frame: OcrFrame, rows: List<OcrLine>, hint: FrameRect?, previous: FrameRect?): Result? {
    val small = rows.filter { it.rect.w in .009.. .285 && it.rect.h in .006.. .065 && it.text.any(Char::isLetter) }
    if (small.isEmpty()) return null
    val rails = hint?.takeIf { p -> small.any { inside(it.rect,p) } }
      ?: locate(frame,small,previous)
      ?: lightColumn(frame,small,previous) ?: return null
    // Reflections can cut off one end of the rails. Recover a tightly spaced
    // stack of text still fully inside the horizontal phone column.
    val column = rows.filter { it.rect.x >= rails.x-.009 && it.rect.right <= rails.right+.009 &&
      it.rect.h in .006.. .055 && it.rect.w < rails.w*.98 }.sortedBy { it.rect.y }
    var bottom = rails.bottom
    for (line in column) {
      if (line.rect.bottom <= bottom) continue
      if (line.rect.y-bottom > .048 || line.rect.bottom-rails.y > minOf(.9,rails.w*4.4)) break
      if (column.none { it !== line && abs(it.rect.cy-line.rect.cy)<.062 &&
        (it.group==line.group || abs(it.rect.x-line.rect.x)<.022) }) break
      bottom = minOf(1.0,line.rect.bottom+.009)
    }
    val panel = if (bottom > rails.bottom) rails.copy(h=bottom-rails.y) else rails
    val chat = rows.filter { inside(it.rect,panel) }
    if (chat.isEmpty()) return null
    val local = chat.map {
      val r = it.rect
      val x=((r.x-panel.x)/panel.w).coerceIn(0.0,.999)
      val y=((r.y-panel.y)/panel.h).coerceIn(0.0,.999)
      it.copy(rect=FrameRect(x,y,minOf(r.w/panel.w,1-x),minOf(r.h/panel.h,1-y)))
    }
    val left = (panel.x*frame.width).toInt()
    val top = (panel.y*frame.height).toInt()
    val w = (panel.w*frame.width).toInt()
    val h = (panel.h*frame.height).toInt()
    val reader = BubbleReader(w,h,true) { x,y -> frame.light(x+left,y+top)*0x010101 }
    val messages = reader.messages(local)
    if (messages.isEmpty()) return null
    return Result(panel,messages,rows.filterNot { inside(it.rect,panel) })
  }

  // Full-screen fallback independent of the small detector. OCR proposes
  // the column, then high-resolution samples verify the two thin rim lines.
  // Allow the rim to lean and momentarily blend into a light background.
  private fun lightColumn(f: OcrFrame, rows: List<OcrLine>, previous: FrameRect?): FrameRect? {
    val dx = maxOf(1,f.width/400)
    val step = maxOf(1,f.height/120)
    fun edge(x: Int,y: Int,dir: Int): Boolean {
      val inner = f.light(x+dir*dx*2,y)
      return inner >= 145 && inner-minOf(f.light(x,y),f.light(x-dir*dx,y)) >= 18
    }
    fun supported(p: FrameRect): Boolean {
      var count = 0
      val line = (p.x*f.width).roundToInt()
      val end = (p.right*f.width).roundToInt()
      for (i in 1..16) {
        val y = ((p.y+p.h*i/17)*f.height).roundToInt()
        if ((-5..5).any { edge(line+it*dx,y,1) } &&
            (-5..5).any { edge(end+it*dx,y,-1) }) count++
      }
      return count >= 9
    }
    if (previous!=null && rows.any { inside(it.rect,previous) } && supported(previous)) return previous
    // An aligned stack is only a proposal. Reject menus and captions lacking
    // both a compact bright header and distinct sides along the body.
    for (row in rows.sortedByDescending { it.rect.w }.take(12)) {
      val r = row.rect
      if (r.w !in .045.. .225) continue
      val x = (r.cx*f.width).roundToInt()
      for (y in step*5 until f.height*2/5 step maxOf(1,step/2)) {
        if (y >= r.y*f.height) break
        for (shift in -6..6) {
          val cx = x + shift*f.width/100
          if (cx !in f.width/8..f.width*7/8 || f.light(cx,y)>130) continue
          if ((-2..2).any { f.light(cx+it*dx,y)>145 }) continue
          if ((-4..4).any { f.light(cx+it*dx,y-2*step)<150 || f.light(cx+it*dx,y+2*step)<150 }) continue
          if (f.light(cx-10*dx,y)<150 || f.light(cx+10*dx,y)<150) continue
          val p = FrameRect(cx.toDouble()/f.width-.11,y.toDouble()/f.height+.016,.23,.61)
          if (p.bottom<=1 && inside(r,p) && supported(p)) return p
        }
      }
    }
    return null
  }

  // Find long paired edges in either polarity, allowing interruption by scrolling.
  // Reject a column of ordinary menu text unless both rails terminate together.
  private fun locate(f: OcrFrame, rows: List<OcrLine>, previous: FrameRect?): FrameRect? {
    val sx = maxOf(1,f.width/480)
    val sy = maxOf(1,f.height/100)
    val peaks = ArrayList<Pair<Int,Int>>()
    for (x in sx*2 until f.width-sx*2 step sx) {
      var support=0
      for (y in sy until f.height step sy)
        if (abs(f.light(x-sx,y)-f.light(x+sx,y))>=22) support++
      if (support*sy > f.height*.235) {
        val last=peaks.lastOrNull()
        if (last==null || x-last.first > 3*sx) peaks.add(x to support)
        else if (support>last.second) peaks[peaks.lastIndex]=x to support
      }
    }
    val rails=peaks.sortedByDescending { it.second }.take(12).map { it.first }.sorted()
    var best: FrameRect?=null
    var score=0
    for (l in rails) for (r in rails) {
      val span = (r-l).toDouble()/f.width
      if (span !in .105.. .29 || rows.none { it.rect.cx*f.width in l.toDouble()..r.toDouble() }) continue
      var first=-1; var last=-1; var both=0
      for (y in sy until f.height step sy) {
        val a=f.light(l+sx,y)-f.light(l-sx,y)
        val b=f.light(r-sx,y)-f.light(r+sx,y)
        if (abs(a)<20 || abs(b)<20 || a*b<=0) continue
        if (first<0) first=y
        last=y; both++
      }
      val h=last-first+sy
      if (h < f.height*.36 || h > f.height*.97 || (r-l).toDouble()/h !in .32.. .74 ||
          both*sy < h*.52 || first<sy || last+sy>=f.height) continue
      val p=FrameRect(l.toDouble()/f.width,first.toDouble()/f.height,span,h.toDouble()/f.height)
      val group=rows.filter { inside(it.rect,p) }
      if (group.isEmpty()) continue
      fun cap(y: Int) = (1..9).count { j ->
        val x=l+(r-l)*j/10
        abs(f.light(x,y+sy*2)-f.light(x,y-sy*2))>=20
      }>=5
      val ends=(if (cap(first)) 1 else 0)+(if (cap(last)) 1 else 0)
      val retained=previous!=null && p.overlap(previous)>.78 && p.distance(previous)<.055
      if (!retained && (ends==0 || (ends<2 && group.size<2))) continue
      val weight=both+group.size*4+ends*8+if(retained) 20 else 0
      if (weight>score) { best=p;score=weight }
    }
    return best
  }

  fun anchor(panel: FrameRect, local: FrameRect) =
    FrameRect(panel.x,panel.y+local.y*panel.h,panel.w,local.h*panel.h)

  // The TV computes its maximum font size from the supplied line count.
  // A paragraph may wrap differently in Turkish. Give it spare height up to
  // the next anchor (clamped by the TV), with an opaque high-contrast fill.
  fun readable(box: OverlayBox): OverlayBox {
    val paint = box.bubble
    val rgb = paint?.rgb ?: 0x102138
    val luma = ((rgb shr 16 and 255)*299+(rgb shr 8 and 255)*587+(rgb and 255)*114)/1000
    val background = if (luma in 96..175) 0x102138 else rgb
    val lines = ((box.text.length+29)/30).coerceIn(1,8)
    val height = minOf(1.0-box.rect.y,maxOf(box.rect.h,lines*.027))
    return box.copy(rect=box.rect.copy(h=height),
      bubble=Bubble(background,paint?.lane ?: Lane.LEFT,minOf(lines,paint?.lines ?: 1)))
  }

  // Tizen 3.3.2 interprets phone=true as applying to every block. For mixed
  // frames preposition only phone rows and preserve normal HUD coordinates.
  fun beside(panel: FrameRect, local: FrameRect, left: Boolean = panel.cx>=.5,
             preferred: Double = .32): FrameRect {
    val width=minOf(preferred,(if(left) panel.x else 1-panel.right)-.026)
    val x=if(left) panel.x-width-.016 else panel.right+.016
    return anchor(panel,local).copy(x=x,w=width)
  }

  // The general TV renderer wraps long Turkish rows and nudges the next
  // label down. Reserve the estimated 720p height. Use the opposite side
  // only when a collision is likely and there is room for the TV minimum.
  fun mixed(panel: FrameRect, local: List<OverlayBox>): List<OverlayBox> {
    val bottom = DoubleArray(2)
    val room = doubleArrayOf(panel.x,1-panel.right)
    val primary = if (panel.cx>=.5) 0 else 1
    return local.sortedBy { it.rect.y }.map { box ->
      val y = panel.y + box.rect.y*panel.h
      val other = 1-primary
      val lane = if (y<bottom[primary] && y>=bottom[other] && room[other]>=.30) other else primary
      val r = beside(panel,box.rect,lane==0,if (box.text.length>50) .414 else .32)
      val charsPerLine = maxOf(1,(r.w*1280/14).toInt()-2)
      val count = (box.text.length+charsPerLine-1)/charsPerLine
      bottom[lane] = y+maxOf(r.h,.014+.042*count)
      box.copy(rect=r,bubble=null)
    }
  }
}
