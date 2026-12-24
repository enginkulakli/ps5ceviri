package expo.modules.ps5translator.core

/** The OCR lifetime belongs to Android. The TV timer is a safety net for a
 * broken connection, not a reason to send or render the caption again. */
internal class CaptionLease {
  private var renewAt = 0L
  private var current: SubtitleCaption? = null

  fun clear() { current = null; renewAt = 0L }

  fun due(shown: SubtitleCaption, now: Long): Boolean =
    shown !== current || now >= renewAt

  fun publish(server: SubtitleServerCore, shown: SubtitleCaption, now: Long, interval: Long): SendResult? {
    val ttl = maxOf(shown.until - now, 2500L, 2*interval + 800)
    renewAt = now + ttl / 2
    current = shown
    // The refresh frame changes only the JS timer. Resend the actual text
    // once if a restarted server lost its snapshot.
    if (server.refresh(shown.text, ttl)) return null
    return server.send(shown.text, force = true, ttlMs = ttl)
  }
}
