package expo.modules.ps5translator.core

/** Never wait for an older line. When responses lag one cue behind, a
 * just-completed line can fill the gap until the current result is ready. */
internal class CaptionDelivery {
  private var current = ""
  private var lastSeen = 0L
  private var pending = ""
  private var pendingAt = 0L

  fun clear() {
    current = ""
    pending = ""
    lastSeen = 0L
    pendingAt = 0L
  }

  fun select(previous: SubtitleCaption?, source: String, translated: String?, seenAt: Long,
             now: Long, ttl: Long, minimum: Long, cached: (String) -> String?): SubtitleCaption? {
    if (source.isEmpty()) clear()
    if (current != source) {
      pending = current.takeIf { it != previous?.source }.orEmpty()
      pendingAt = lastSeen
      current = source
    }
    lastSeen = seenAt
    if (translated != null || previous?.source == source ||
        now-pendingAt >= minOf(750L,ttl) || now-seenAt >= ttl) pending = ""
    if (pending.isNotEmpty()) {
      val prior = cached(pending)
      if (prior != null) {
        val done = pending
        pending = ""
        return SubtitleCaption.select(previous,done,prior,pendingAt,now,ttl,minimum)
      }
    }
    return SubtitleCaption.select(previous,source,translated,seenAt,now,ttl,minimum)
  }
}
