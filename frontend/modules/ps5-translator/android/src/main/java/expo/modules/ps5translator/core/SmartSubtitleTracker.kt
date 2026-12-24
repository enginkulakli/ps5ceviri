package expo.modules.ps5translator.core

/**
 * Smart subtitle tracker that tolerates minor OCR jitter, punctuation/casing flicker, and brief
 * OCR dropouts while detecting real line, speaker, number, and negation changes immediately.
 */
internal class SmartSubtitleTracker(
  private val intervalMs: Long,
  private val confirmations: Int = 2,
) {
  private var count = 0
  private var candidate = ""
  private var candidateAt = 0L
  private var candidateStartedAt = 0L
  private var consecutiveMisses = 0
  var confirmationMs = 0L
    private set
  var generation = 0L
    private set
  var text = ""
    private set
  var canonical = ""
    private set
  var seenAt = 0L
    private set

  fun observe(raw: String, now: Long, reliable: Boolean = false): Boolean {
    val normalized = if (raw == text) text else SmartTextMatcher.normalizeDisplay(raw)
    if (normalized.isBlank()) {
      consecutiveMisses++
      return false
    }
    consecutiveMisses = 0

    // If equivalent to the currently displayed subtitle, keep existing translation & extend lifetime.
    if (text == normalized || (text.isNotEmpty() && SmartTextMatcher.equivalentDisplay(text, normalized))) {
      seenAt = now
      candidate = ""
      count = 0
      return false
    }

    val continuing = candidate.isNotEmpty() &&
      SmartTextMatcher.equivalentDisplay(candidate, normalized) &&
      now - candidateAt <= maxOf(1400, intervalMs * 2 + 200)
    count = if (continuing) count + 1 else 1
    if (!continuing) {
      candidateStartedAt = now
      candidate = normalized
    } else if (normalized.length > candidate.length && reliable) {
      // Prefer cleaner/fuller reliable reading of the same candidate.
      candidate = normalized
    }
    candidateAt = now

    // Fast acceptance for single-read config or reliable centered read in 2-read mode.
    if (count < confirmations && !(confirmations == 2 && reliable)) return false

    confirmationMs = now - candidateStartedAt
    text = candidate
    canonical = SmartTextMatcher.canonicalKey(text)
    seenAt = now
    generation++
    candidate = ""
    count = 0
    return true
  }

  fun translationSource(now: Long, ttl: Long): String {
    if (candidate.isNotEmpty() && now - candidateAt < ttl) return candidate
    return text.takeIf { now - seenAt < ttl }.orEmpty()
  }

  fun nextScanInterval(now: Long): Long {
    if (intervalMs > 300) return intervalMs
    if (confirmations == 2 && count == 1 && now - candidateAt <= intervalMs) {
      return minOf(50, intervalMs)
    }
    return if (recentlyRead(now)) minOf(180, intervalMs) else intervalMs
  }

  fun readyForPublication(now: Long, ttl: Long): Boolean {
    if (text.isEmpty() || now - seenAt >= ttl) return false
    val activeSource = translationSource(now, ttl)
    return activeSource.isNotEmpty() && SmartTextMatcher.equivalentDisplay(activeSource, text)
  }

  fun recentlyRead(now: Long) =
    (text.isNotEmpty() && now - seenAt < 500) || (candidate.isNotEmpty() && now - candidateAt < 500)

  fun expire(now: Long, ttl: Long): Boolean {
    if (text.isNotEmpty() && now - seenAt >= ttl) {
      text = ""
      canonical = ""
      seenAt = 0
      generation++
      return true
    }
    return false
  }

  fun clear() {
    text = ""
    canonical = ""
    seenAt = 0
    candidate = ""
    count = 0
    consecutiveMisses = 0
    generation++
  }
}
