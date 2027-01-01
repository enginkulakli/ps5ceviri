package expo.modules.ps5translator.core

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

/** Pixel-only probe for the portrait handset in GTA's 16:9 Remote Play feed. */
internal class GtaPhoneDetector {
  data class Hit(val screen: FrameRect, val frame: Boolean, val edges: Boolean,
                 val status: Boolean, val bubbles: Boolean, val continuity: Int, val content: Boolean = false) {
    val score get() = (if (frame) 1 else 0) + (if (edges) 1 else 0) +
      (if (status) 1 else 0) + (if (bubbles) 1 else 0)
  }

  private companion object {
    const val W = 256
    const val H = 144
    const val STEP = 2
    const val CONTRAST = 26
    val tilts = intArrayOf(0, -1, 1, -2, 2)
  }
  var reason = "FRAME_INVALID"
    private set
  private val pixels = IntArray(W * H)
  private val rising = IntArray(W)
  private val falling = IntArray(W)
  private val offsets = IntArray(H)

  // Absolute reads leave the MediaCodec planes untouched. No bitmap or chroma conversion.
  fun detect(yPlane: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int,
             left: Int = 0, top: Int = 0): Hit? {
    proposal = null
    reason = "FRAME_INVALID"
    if (width < W || height < H || width.toDouble()/height !in 1.65..1.90 ||
      rowStride <= 0 || pixelStride <= 0 || left < 0 || top < 0) return null
    val start = yPlane.position() + top * rowStride + left * pixelStride
    if (start.toLong() + (height-1L)*rowStride + (width-1L)*pixelStride >= yPlane.limit()) return null
    fun sample(phaseX: Int, phaseY: Int) {
      for (y in 0 until H) {
        val row = start + (4*y+phaseY)*height/(4*H)*rowStride
        for (x in 0 until W) {
          pixels[y*W+x] = yPlane.get(row + (4*x+phaseX)*width/(4*W)*pixelStride).toInt() and 255
        }
      }
    }
    sample(2,2)
    val first=classify()
    if (first!=null && (first.score>=3 || first.content)) return first
    val original=reason
    // At rest, the same sub-pixel earpiece or rail can fall between sample
    // points on every frame. Recheck the same image on offset grids only
    // for a plausible panel. Do not spend extra OCR or wait for movement.
    if (original=="AMBIGUOUS" || original=="NO_RAILS") return first
    if (width==W && height==H) {
      proposal=portrait()
      return first
    }
    var outline: FrameRect? = null
    for (phase in 0..2) {
      sample(if(phase==1) 2 else 1, if(phase==2) 2 else 1)
      val alternate=if (first==null) lightHandset() ?: backlitHandset() else classify()
      if (alternate!=null && (alternate.score>=3 || alternate.content)) {
        reason="PHONE_PHASE"
        return alternate
      }
      if (outline==null) outline=portrait()
    }
    if (outline==null) {
      sample(2,2)
      outline=portrait()
    }
    proposal=outline
    reason=original
    return first
  }

  // A previously verified panel is still visible when both long side borders
  // persist at the old position. Check fresh pixels, never elapsed time or
  // zero motion. A flat background or a single unrelated edge cannot hold it.
  fun supports(box: FrameRect): Boolean {
    if (reason == "FRAME_INVALID" || reason == "AMBIGUOUS") return false
    val l = (box.x*W).roundToInt()
    val r = (box.right*W).roundToInt()-1
    if (l<3 || r>=W-3 || r-l<20 || box.h<.31) return false
    val radius = ((r-l)/7).coerceIn(4,8)
    // Vote for a coherent border, allowing a small perspective tilt.
    fun side(x: Int, dir: Int, polarity: Int): Int {
      var best=0
      for (offset in -radius..radius) {
        val edge=x+offset
        if (edge !in 4 until W-4) continue
        var matches=0
        for (i in 1..18) {
          val y=((box.y+box.h*i/19)*H).toInt().coerceIn(0,H-1)
          val p=y*W+edge
          val a=pixels[p+dir*2]
          val c=pixels[p+dir*3]
          val b=if(polarity>0) minOf(pixels[p],pixels[p-dir],pixels[p-dir*2])
            else maxOf(pixels[p],pixels[p-dir],pixels[p-dir*2])
          if (abs(a-c)<=28 && polarity*(a-b)>=18 && polarity*(c-b)>=14) matches++
        }
        best=maxOf(best,matches)
        if (best==18) break
      }
      return best
    }
    fun paired(sign: Int): Boolean {
      val left=side(l,1,sign)
      if (left<10) return false
      val right=side(r,-1,sign)
      return right>=10 && left+right>=24
    }
    return paired(1) || paired(-1)
  }

  // A missing speaker slot must not force a subtitle-only loop. Look for
  // opposed, persistent edges at the same height. This lower-confidence
  // proposal is used only to locate text for an independent OCR check.
  var proposal: FrameRect? = null
    private set

  private fun portrait(): FrameRect? {
    rising.fill(0)
    falling.fill(0)
    fun edge(p: Int, dir: Int): Boolean {
      val inside=pixels[p+dir*2]
      return inside>=96 && abs(inside-pixels[p+dir*3])<=24 &&
        inside-minOf(pixels[p],pixels[p-dir])>=21
    }
    for (y in 4 until H-4 step 2) for (x in 4 until W-4) {
      val p=y*W+x
      if (edge(p,1)) rising[x]++
      if (edge(p,-1)) falling[x]++
    }
    var best = 0
    var panel: FrameRect? = null
    for (l in 4 until W-30) {
      if (rising[l]<21 || rising[l]<rising[l-1] || rising[l]<=rising[l+1]) continue
      for (r in l+26..minOf(W-5,l+66)) {
        if (falling[r]<21 || falling[r]<falling[r-1] || falling[r]<=falling[r+1]) continue
        val w=r-l
        var count=0
        var top=0
        var bottom=0
        for (y in 4 until H-4 step 2) {
          val row=y*W
          // Stay near the two peaks while following the slight lean
          // caused by movement. Reject scattered edges in the scenery.
          fun nearby(x: Int,d: Int): Boolean {
            for (dx in -2..2) if (x+dx in 4 until W-4 && edge(row+x+dx,d)) return true
            return false
          }
          if (!nearby(l,1) || !nearby(r,-1)) continue
          if (count==0) top=y
          count++
          bottom=y
        }
        val h=bottom-top+2
        if (h !in 56..126 || w*100 !in 38*h..70*h || count*2 < h*.61) continue
        val score=count*2+rising[l]+falling[r]
        if (score<=best) continue
        best=score
        panel=FrameRect((l-2.0)/W,(top-3.0)/H,(w+4.0)/W,minOf(H-top+3.0,h+6.0)/H)
      }
    }
    return panel
  }

  private fun classify(): Hit? {
    lightHandset()?.let {
      reason = "LIGHT_HANDSET"
      return it
    }
    backlitHandset()?.let {
      reason = "BACKLIT_PHONE"
      return it
    }
    reason = "NO_RAILS"
    var best: Hit? = null
    var ambiguous = false
    // A slight lean is common while the player is moving. Vote for pairs
    // of vertical edges in the same orientation, then inspect only those pairs.
    for (tilt in tilts) {
      var remaining = 48
      rising.fill(0)
      falling.fill(0)
      for (y in 0 until H) {
        val shift = ((y-H/2)*tilt/20.0).roundToInt()
        offsets[y] = shift
        if (y % STEP != 0) continue
        val row = y*W + shift
        for (x in maxOf(2,2-shift) until minOf(W-2,W-2-shift)) {
          val diff = pixels[row+x+1] - pixels[row+x-2]
          if (diff >= CONTRAST) rising[x]++ else if (diff <= -CONTRAST) falling[x]++
        }
      }
      // Evaluate strong pairs first. Busy scenery can otherwise exhaust
      // the budget from the left before we reach the phone on the right.
      val strong = ((rising.maxOrNull() ?: 0) + (falling.maxOrNull() ?: 0)) * 4 / 5
      for (pass in 0..1) for (l in 3 until W-27) {
        if (remaining <= 0) break
        if (rising[l] < 22 || rising[l] <= rising[l-1] || rising[l] < rising[l+1]) continue
        for (r in l+24..minOf(W-4,l+74)) {
          if (falling[r] < 22 || falling[r] <= falling[r-1] || falling[r] < falling[r+1]) continue
          if ((rising[l] + falling[r] >= strong) != (pass == 0)) continue
          if (--remaining < 0) break
          reason = "GEOMETRY"
          val hit = assess(l,r) ?: continue
          val previous = best
          if (previous == null || hit.score > previous.score) {
            best = hit
            ambiguous = false
          } else if (hit.score == previous.score) {
            // Two equally plausible, spatially distinct phones are ambiguous.
            if (hit.screen.overlap(previous.screen) < .35 &&
              abs(hit.continuity - previous.continuity) <= 8) ambiguous = true
            if (hit.continuity > previous.continuity) best = hit
          }
        }
      }
    }
    reason = when {
      ambiguous -> "AMBIGUOUS"
      best == null -> reason
      best.score >= 3 -> "STRONG"
      best.content -> "LIST_OR_SINGLE"
      else -> "LOW_VOTES"
    }
    return if (ambiguous) null else best
  }

  // A light bezel on bright pavement has no continuous dark rails. The earpiece
  // is a short dark slot surrounded by a light header. Require a portrait body
  // with two persistent contours below it, not merely a horizontal text stroke.
  private fun lightHandset(): Hit? {
    var best: Hit? = null
    var budget = 12
    for (y in 7..H-75) {
      val row = y*W
      for (cx0 in 26 until W-26) {
        val i = row+cx0
        if (pixels[i] > 140 || pixels[i-1]-pixels[i] < 32) continue
        var len = 1
        while (len <= 12 && pixels[i+len] < 150) len++
        if (len !in 5..12 || pixels[i+len] < 158) continue
        val cx = cx0+len/2
        if (cx !in 33 until W-33) continue
        var surround = 0
        for (k in -16..16) {
          if (pixels[row+cx+k-2*W] >= 158) surround++
          if (pixels[row+cx+k+2*W] >= 158) surround++
        }
        if (surround < 59) continue
        if (--budget < 0) return best
        var left = 0
        var right = 0
        var light = 0
        var last = 0
        for (dy in 5..minOf(105,H-y-2) step 2) {
          val p = row+dy*W+cx
          var l = false
          var r = false
          for (k in 19..32) {
            if (pixels[p-k+2]-pixels[p-k] >= 21) l = true
            if (pixels[p+k-2]-pixels[p+k] >= 21) r = true
          }
          if (l) left++
          if (r) right++
          if (l && r) last = dy
          if (pixels[p-16] >= 155 || pixels[p+16] >= 155) light++
        }
        if (minOf(left,right)<24 || light<29 || last<68) continue
        // Prefer the centred home indicator. Require stronger rails when it
        // is hidden. Wide message bands cannot be a home indicator.
        var height = 0
        for (dy in 77..minOf(102,H-y-3)) {
          val p = row+dy*W+cx
          if (pixels[p-9]<148 || pixels[p+10]<148) continue
          var dark = 0
          for (k in -5..6) if (pixels[p+k]<145 && pixels[p+k+2*W]-pixels[p+k]>38) dark++
          if (dark in 3..8) { height=dy; break }
        }
        if (height == 0 && (minOf(left,right)<30 || last<80)) continue
        val span = if (height==0) minOf(91,H-y-2) else height
        val half = (span*.31).roundToInt()
        val box = FrameRect((cx-half).toDouble()/W,(y+3.0)/H,(2*half+2.0)/W,(span-5.0)/H)
        val candidate = Hit(box,true,true,true,false, minOf(100,minOf(left,right)*200/span))
        val prior = best
        if (prior != null && prior.screen.distance(box)>.10) return null
        if (prior == null || candidate.continuity > prior.continuity) best = candidate
      }
    }
    return best
  }

  // At night the bezel itself can be darker than the daylight slot threshold.
  // Match a short local dip in a uniform header, then verify the illuminated
  // screen below it. A photo may fill most of the centre of the display.
  private fun backlitHandset(): Hit? {
    var best: Hit? = null
    var budget = 12
    for (y in 7..H-80) for (x in 33 until W-33) {
      val p = y*W+x
      val ink = pixels[p]
      if (ink > 147 || pixels[p-5]-ink < 26 || pixels[p+5]-ink < 26) continue
      val shade = minOf(pixels[p-10],pixels[p+10],pixels[p-2*W],pixels[p+2*W])
      if (shade-ink < 23 || pixels[p-2] > shade-16 || pixels[p+2] > shade-16) continue
      if (abs(pixels[p-10]-pixels[p+10])>32) continue
      var rim = 0
      for (dx in -15..15) {
        if (abs(pixels[p+dx-2*W]-shade)<38) rim++
        if (abs(pixels[p+dx+2*W]-shade)<38) rim++
      }
      if (rim < 52) continue
      if (--budget < 0) return best
      var pairs = 0
      var top = 0
      var bottom = 0
      var half = 0
      for (dy in 3..minOf(106,H-y-1) step 2) {
        val row = p+dy*W
        fun rail(sign: Int): Int {
          for (k in 18..30) {
            val outer = row+sign*k
            if (pixels[outer-sign*2] >= 169 && pixels[outer-sign*2]-pixels[outer] >= 27) return k
          }
          return 0
        }
        val l = rail(-1)
        val r = rail(1)
        if (l==0 || r==0 || abs(l-r)>9) continue
        if (top==0) top=dy
        bottom=dy
        pairs++
        half+=l+r
      }
      if (top !in 3..11 || bottom-top < 70 || pairs*5 < (bottom-top)*2) continue
      val radius = (half+pairs)/(2*pairs)+2
      if (radius*2.0/(bottom-top) !in .40.. .69) continue
      val panel = FrameRect((x-radius).toDouble()/W,(y+top-1.0)/H,
        2.0*radius/W,(bottom-top+2.0)/H)
      if (best != null && best.screen.distance(panel)>.10) return null
      val score = minOf(100,200*pairs/(bottom-top+2))
      if (best==null || score>best.continuity) best=Hit(panel,true,true,true,false,score)
    }
    return best
  }

  private fun value(x: Int, y: Int) = pixels[y*W+(x+offsets[y]).coerceIn(0,W-1)]

  private fun assess(l: Int, r: Int): Hit? {
    val w = r-l
    var first = -1
    var last = -1
    // Ignore isolated edge pairs in the moving scene above and below
    // the display. Keep the longest run of locally continuous rails.
    var history = 0
    var start = -1
    var end = -1
    for (y in 2 until H-2) {
      val paired = value(l+1,y)-value(l-2,y) >= CONTRAST && value(r-2,y)-value(r+1,y) >= CONTRAST
      history = ((history shl 1) and 255) or (if (paired) 1 else 0)
      if (!paired || Integer.bitCount(history) < 5) continue
      if (start < 0 || y-end > 12) start = y - (31 - Integer.numberOfLeadingZeros(history))
      end = y
      if (end-start > last-first) { first = start; last = end }
    }
    val h = last-first+1
    if (h !in 64..137 || w*100 !in 38*h..65*h) return null
    var both = 0
    var bezel = 0
    for (y in first..last) {
      if (value(l+1,y)-value(l-2,y) < CONTRAST || value(r-2,y)-value(r+1,y) < CONTRAST) continue
      both++
      if (value(l-2,y) < 119 && value(r+1,y) < 119) bezel++
    }
    if (both*100 < h*76) return null

    fun cap(y: Int, dir: Int): Int {
      var n = 0
      for (x in l+w/8 until r-w/8) {
        val inside = value(x,(y+dir*4).coerceIn(0,H-1))
        val outside = value(x,(y-dir*3).coerceIn(0,H-1))
        if (inside-outside >= CONTRAST) n++
      }
      return n
    }
    // A perspective view or a rounded corner shortens one side. Search
    // near each end for a continuous boundary, never down in the chat.
    fun hasCap(end: Int, dir: Int): Boolean {
      for (dy in -8..8) {
        val y = end + dy
        if (y in 2 until H-2 && cap(y,dir)*2 >= w) return true
      }
      return false
    }
    val edges = hasCap(first,1) && hasCap(last,-1)
    // Two dark side rails and a bottom chin continuing below the display.
    var chin = 0
    if (last+4 < H) for (x in l until r) if (value(x,last+4) < 125) chin++
    val frame = bezel*10 >= h*6 && chin*10 >= w*7
    // Small separated icon/text clusters in the top strip, with blank
    // space between them. A horizontal menu separator alone cannot qualify.
    var groups = 0
    var headerInk = 0
    val inset = maxOf(2,w/24)
    for (x in l+inset until r-inset) {
      var low = 255
      var high = 0
      for (y in first+2..first+maxOf(6,h/12)) {
        val v = value(x,y)
        low = minOf(low,v)
        high = maxOf(high,v)
      }
      if (high-low < 24) continue
      headerInk++
      groups = groups or when {
        x-l < w*.26 -> 1
        x-l in (w*.36).toInt()..(w*.64).toInt() -> 2
        x-l > w*.74 -> 4
        else -> 0
      }
    }
    val status = Integer.bitCount(groups) >= 2 && headerInk*10 <= 6*w
    // A stack of detached cards has gaps exposing the background all
    // the way across both rails. Do not count that as a handset.
    var breaks = 0
    var interrupted = false
    for (y in first+h/10 until last-h/12) {
      val rail = (value(l-2,y)+value(r+1,y))/2
      var visible = 0
      for (x in l until r) if (value(x,y) > rail+18) visible++
      val blank = visible*8 < w && abs(value(l+1,y)-value(l-2,y)) < CONTRAST &&
        abs(value(r-2,y)-value(r+1,y)) < CONTRAST
      if (blank && !interrupted && ++breaks >= 2) return null
      interrupted = blank
    }
    // Look for multiple filled, inset horizontal message bands. Glyph
    // holes are tolerated, full-width bars and tiny icons are excluded.
    var bands = 0
    var textRows = 0
    var textRun = 0
    var longest = 0
    var run = 0
    var gap = 0
    for (y in first+h/8..last-2) {
      val a = value(l+inset,y)
      val b = value(r-inset-1,y)
      var count = 0
      if (abs(a-b) <= 40) {
        val bg = (a+b)/2
        for (x in l+inset+1 until r-inset-1) if (abs(value(x,y)-bg) >= 28) count++
      }
      // Sparse text runs cover inbox rows that do not have filled bubbles.
      if (count*100 in 8*w..72*w) {
        if (++textRun == 2) textRows++
      } else textRun = 0
      if (count*100 in 22*w..88*w) {
        if (gap >= 2) run = 0
        gap = 0
        run++
        longest = maxOf(longest,run)
        if (run == maxOf(3,h/26)) bands++
      } else gap++
    }
    val x0 = l + minOf(offsets[first],offsets[last])
    val x1 = r + maxOf(offsets[first],offsets[last])
    if (x0 < 0 || x1 > W) return null
    return Hit(FrameRect(x0.toDouble()/W, first.toDouble()/H, (x1-x0).toDouble()/W, h.toDouble()/H),
      frame, edges, status, bands >= 2, both*100/h,
      frame && edges && both*100 >= 84*h && (textRows >= 3 ||
        (bands == 1 && longest in 4..h/4)))
  }
}

/** Once a candidate appears, demand the very next two decoder frames, even during OCR. */
internal class GtaPhoneGate {
  var screen: FrameRect? = null
    private set
  private var candidate: FrameRect? = null
  private var matches = 0
  private var misses = 0
  private var lastProbe = -1L
  val uncertain get() = misses > 0

  private var support = -1L
  private var lastGood = -1L
  private var bridge = false
  private var detailCount = 0
  fun due(now: Long) = lastProbe < 0 || matches > 0 || detailCount > 0 ||
    (misses > 0 && now-lastProbe >= 30) || now-lastProbe >= 150

  // Only sustain an already open phone. No amount of background
  // stability can create a new session or prevent a genuine close.
  fun observeFrame(hit: GtaPhoneDetector.Hit?, now: Long, detector: GtaPhoneDetector): Boolean {
    val old = screen
    val confirmed = detector.proposal?.let { old != null && old.overlap(it)>.8 && old.distance(it)<.06 }
    if (old != null && (hit == null || (hit.score < 3 && !hit.content)) &&
        (confirmed == true || detector.supports(old))) {
      lastProbe = now
      support = now
      misses = 0
      clearCandidate()
      return true
    }
    observe(hit,now)
    return false
  }

  fun observe(hit: GtaPhoneDetector.Hit?, now: Long) {
    val old = screen
    val box = hit?.screen
    val strong = hit != null && hit.score >= 3
    val detailed = hit?.content == true
    val outline = hit != null && hit.frame && hit.edges && hit.continuity >= 80
    val prior = candidate
    val same = box != null && prior != null && now-lastProbe <= 400 &&
      prior.distance(box) < .065 && abs(prior.h-box.h) < .09 && abs(prior.w-box.w) < .05
    lastProbe = now
    if (old != null && box != null && abs(old.h-box.h) < .12 && abs(old.w-box.w) < .07 &&
      ((old.distance(box) <= .22 && strong) ||
        (old.distance(box) <= .06 && (detailed || (outline && now-lastGood <= 650))))) {
      clearCandidate()
      misses = 0
      support = now
      if (strong || detailed) lastGood = now
      // Hold the crop across two rows of quantisation noise. The bottom
      // rail can be hidden by a prompt while the header remains stationary.
      val fixedTop = abs(old.cx-box.cx) <= .014 && abs(old.y-box.y) <= .016 &&
        abs(old.w-box.w) <= .016
      val clipped = fixedTop && old.h-box.h in .03.. .12
      if ((strong || detailed) && !clipped && (!fixedTop || abs(old.h-box.h) > .029)) screen = box
      return
    }
    if (!same) clearCandidate()
    when {
      strong || detailed -> {
        candidate = box
        if (strong) matches++
        detailCount++
      }
      // Bridge one frame only when both rails and caps still agree with this candidate.
      outline && same && matches > 0 && !bridge -> bridge = true
      else -> clearCandidate()
    }
    if (matches >= 3 || detailCount >= 4) {
      screen = box
      support = now
      lastGood = now
      misses = 0
      clearCandidate()
    } else if (old != null && ++misses >= 3 && now-support >= 210) reset()
  }

  // The independent full-resolution path already verified portrait boundaries
  // and actual text. Keep using the same close and mode-return logic.
  fun adopt(chat: ScreenChat.Result, now: Long) {
    require(chat.messages.isNotEmpty())
    screen = chat.panel
    support = now
    lastGood = now
    lastProbe = now
    misses = 0
    clearCandidate()
  }

  fun retainReading(now: Long) {
    if (screen == null) return
    lastProbe = now
    support = now
    lastGood = now
    misses = 0
    clearCandidate()
  }

  private fun clearCandidate() {
    candidate = null
    matches = 0
    detailCount = 0
    bridge = false
  }

  // Message identity and OCR coordinates stay relative to the handset.
  // Reproject even when the phone moved but there was no reason to run OCR.
  fun project(local: FrameRect): FrameRect {
    val phone = screen ?: return local
    return FrameRect(phone.x + phone.w * local.x, phone.y + phone.h * local.y,
      phone.w * local.w, phone.h * local.h)
  }

  // Tizen 3.3.2 infers the side column from the horizontal extent of the rows.
  // Keep that extent independent of bubble width and preserve the original row height.
  fun sideAnchor(local: FrameRect): FrameRect {
    val phone = screen ?: return local
    return project(local).copy(x = phone.x, w = phone.w)
  }

  fun reset() {
    screen = null
    clearCandidate()
    lastGood = -1L
    support = -1L
    misses = 0
    lastProbe = -1L
  }
}
