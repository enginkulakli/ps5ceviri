package expo.modules.ps5translator.core

import kotlin.math.abs

/** Only an explicit manual selection enables the borderless text-column fallback. */
internal class ManualPhone {
  private var misses = 0
  var zoom: FrameRect? = null
    private set

  fun clear() { misses = 0; zoom = null }

  fun miss(hint: FrameRect?, cropped: Boolean): Boolean {
    zoom = if (cropped) null else hint
    return ++misses >= 2
  }

  // A controller legend alone is common in menus. Require a separate
  // text column with message-like rows before attempting borderless entry.
  fun recover(frame: OcrFrame, lines: List<OcrLine>, legend: Boolean): ScreenChat.Result? {
    if (!legend) return null
    val result=read(frame,lines,null,null) ?: return null
    val messages=result.messages
    if (messages.size<2 || messages.none { m ->
        m.text.count(Char::isLetter)>=9 && m.text.contains(' ') && m.text.any(Char::isLowerCase)
      }) return null
    if (messages.maxOf { it.rect.cy }-messages.minOf { it.rect.cy }<.065) return null
    return result
  }

  fun read(frame: OcrFrame, lines: List<OcrLine>, hint: FrameRect?, old: FrameRect?): ScreenChat.Result? {
    val rows = lines.filter {
      val r = it.rect
      r.h in .006.. .065 && r.w in .009.. .285 && it.text.count(Char::isLetter) >= 2 &&
        !RemoteDialogue.isPrompt(it.text,r) && !(r.cy > .79 && r.cx in .36.. .64 && r.w > .21)
    }
    if (rows.isEmpty()) return null
    val chat = ScreenChat.separate(frame,rows,hint,old)
      ?: column(rows,old)?.let { ScreenChat.separate(frame,rows,it,old) }
      ?: return null
    clear()
    return chat
  }

  // Keep a stable horizontal extent as the user scrolls. When no outline is
  // available, use a compact text column with space around the original rows.
  private fun column(rows: List<OcrLine>, old: FrameRect?): FrameRect? {
    val candidates = rows.filter {
      val b = it.rect
      b.cy in .10.. .91 && b.cx in .08.. .94 && b.h<=.049 &&
        !(b.cy>.77 && b.cx in .34.. .66) && !(b.cy>.76 && b.cx>.84)
    }.take(100)
    fun group(cx: Double) = candidates.filter {
      abs(it.rect.cx-cx) < .102 && it.rect.x>=cx-.147 && it.rect.right<=cx+.147
    }
    val best = candidates.maxByOrNull { center ->
      group(center.rect.cx).sumOf { minOf(40,it.text.length) + 6 } +
        if (old!=null && abs(center.rect.cx-old.cx)<.10) 15 else 0
    } ?: return null
    val span = group(best.rect.cx).map { it.rect }.reduce(FrameRect::union)
    if (old!=null && span.x>=old.x-.005 && span.right<=old.right+.005 &&
        span.y>=old.y && span.bottom<=old.bottom) return old
    val width = (span.w+.067).coerceIn(.21,.34)
    val x = (span.cx-width/2).coerceIn(0.0,1.0-width)
    return FrameRect(x,.065,width,.89)
  }
}
