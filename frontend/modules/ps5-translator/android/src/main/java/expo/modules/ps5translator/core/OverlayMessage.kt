package expo.modules.ps5translator.core

internal data class FrameRect(val x: Double, val y: Double, val w: Double, val h: Double) {
  val cx get() = x + w / 2
  val cy get() = y + h / 2

  fun distance(other: FrameRect) = kotlin.math.hypot(cx - other.cx, cy - other.cy)

  fun follow(other: FrameRect): FrameRect {
    val distance = distance(other)
    if (distance > .018) return other
    if (distance < .006 && kotlin.math.abs(w - other.w) < .006 &&
      kotlin.math.abs(h - other.h) < .006) return this
    return FrameRect((x + other.x) / 2, (y + other.y) / 2, (w + other.w) / 2, (h + other.h) / 2)
  }
}

internal data class OverlayBox(val id: Long, val text: String, val rect: FrameRect, val ttlMs: Long, val bubble: Bubble? = null)

internal data class OverlayMessage(val frameWidth: Int, val frameHeight: Int, val blocks: List<OverlayBox>, val phone: Boolean = false) {
  fun encode(): String = buildString {
    append("{\"type\":\"overlay\",\"frameWidth\":").append(frameWidth)
    append(",\"frameHeight\":").append(frameHeight).append(",\"blocks\":[")
    blocks.forEachIndexed { index, block ->
      if (index > 0) append(',')
      append("{\"id\":\"").append(block.id).append("\",\"text\":")
      SubtitleMessage.appendQuoted(this, block.text)
      append(",\"x\":").append(block.rect.x).append(",\"y\":").append(block.rect.y)
      append(",\"w\":").append(block.rect.w).append(",\"h\":").append(block.rect.h)
      append(",\"ttlMs\":").append(block.ttlMs)
      block.bubble?.let { paint ->
        val align = when (paint.lane) {
          Lane.LEFT -> "left"
          Lane.RIGHT -> "right"
          Lane.UNKNOWN -> "center"
        }
        append(",\"bubble\":{\"v\":1,\"rgb\":").append(paint.rgb and 0xffffff)
        append(",\"lines\":").append(paint.lines.coerceIn(1, 20))
        append(",\"align\":\"").append(align).append("\"}")
      }
      append('}')
    }
    append(']')
    if (phone) append(",\"phone\":true")
    append('}')
  }
}
