package expo.modules.ps5translator.core

import kotlin.math.abs

/**
 * Smart Phone Screen block tracker — first priority of v4.1.0.
 *
 * Works for BOTH Remote Play Phone Mode (TV overlay) and on-device screen capture (MediaProjection).
 * Guarantees:
 *  - Independent block tracking by semantic content + screen position (tolerating OCR jitter & box drift).
 *  - Zero re-translation for unchanged blocks or blocks scrolled back into view (served from cache).
 *  - Micro-jitter dead-zone so stationary boxes never vibrate or disappear/reappear.
 *  - Self-OCR feedback loop prevention so displayed translated overlays are never re-OCR'd & re-translated.
 *  - Generation-tagged delayed translation responses so late replies never corrupt updated/scrolled blocks.
 */
internal class SmartPhoneTracker(
  private val stableChat: Boolean = false,
  private val maxMessages: Int = 24,
  private val maxMissedScans: Int = 2,
  private val missGraceMs: Long = 1600L,
) {
  data class Block(
    val id: Long,
    val source: String,
    val canonicalKey: String,
    val rect: FrameRect,
    val verifiedAt: Long,
    val generation: Long,
    val translated: String? = null,
    val missed: Int = 0,
    val snapshot: PhoneSignature? = null,
    val bubble: Bubble? = null,
  )

  private data class Match(val index: Int, val old: Block, val score: Double)

  private var reference: PhoneSignature? = null
  private var previousProbe: PhoneSignature? = null
  private var lastFullAt = Long.MIN_VALUE
  private var unreliableSince: Long? = null
  private var nextId = 0L
  private var nextGeneration = 0L
  private var blocks = emptyList<Block>()

  fun visible(): List<Block> = blocks

  fun translationRequests(): List<Pair<String, String>> = blocks.asSequence()
    .filter { it.translated == null && it.missed == 0 }
    .map { it.source to it.canonicalKey }.distinctBy { it.second }.toList()

  private fun sameMessage(a: String, b: String): Boolean =
    if (a == b) true
    else if (stableChat) SmartTextMatcher.areEquivalent(a.replace('\n', ' '), b.replace('\n', ' '))
    else SmartTextMatcher.areEquivalent(a, b)

  // Regional OCR may return individual lines from a formerly solid bubble.
  // Restore a whole row only when its actual words still match.
  private fun restoreRows(input: MutableList<DetectedText>, scan: PhoneScreen.Scan?) {
    for (old in blocks) {
      val parts = input.filter { part ->
        part.rect.cx in old.rect.x..old.rect.right && part.rect.cy in old.rect.y..old.rect.bottom
      }.sortedWith(compareBy({ it.rect.y }, { it.rect.x }))
      if (parts.isEmpty()) continue
      val words = parts.joinToString(" ") { it.text }
      if (parts.size > 1 && sameMessage(old.source, words)) {
        input.removeAll(parts.toSet())
        input.add(DetectedText(old.source, old.rect, old.bubble))
      } else if (scan != null && scan.full && old.snapshot != null && old.translated != null &&
        words.length >= 12 && words.length < old.source.length && old.source.contains(words) &&
        parts.all { it.rect.h < old.rect.h*.90 } &&
        scan.image.compatible(old.snapshot) && scan.image.regionKey(old.rect)==old.snapshot.regionKey(old.rect)) {
        // A partial reread of an unchanged paragraph is not a replacement.
        input.removeAll(parts.toSet())
        input.add(DetectedText(old.source,old.rect,old.bubble))
      } else if (scan != null && !scan.full && !scan.covers(old.rect) &&
        old.canonicalKey.contains(SmartTextMatcher.canonicalKey(words))) {
        input.removeAll(parts.toSet())
      }
    }
  }

  /**
   * Smart frame probe for Remote Play Phone mode. Uses soft pixel similarity (`regionSimilar`)
   * so H.264 noise and subtle UI glows never trigger unnecessary full-frame OCR.
   */
  fun inspect(current: PhoneSignature, now: Long, handset: Boolean = false): PhoneScreen.Scan? {
    val probe = previousProbe
    previousProbe = current
    val before = reference
    if (before == null || !current.compatible(before)) return PhoneScreen.Scan(current, emptyList())
    // The opening animation can produce a perfectly still but empty first
    // read. A sample with no recognised rows is not a usable reference.
    if ((handset && blocks.isEmpty()) || blocks.any { it.missed > 0 } ||
        (blocks.isEmpty() && now - lastFullAt >= 1500L)) {
      return PhoneScreen.Scan(current, emptyList())
    }
    val dirty = current.changes(before)
    if (dirty.isEmpty()) {
      if (handset && probe!=null && current.fineChange(before,probe))
        return PhoneScreen.Scan(current,emptyList())
      unreliableSince = null
      blocks = blocks.map { it.copy(verifiedAt = now, missed = 0) }
      return null
    }
    val moving = if (probe == null) dirty else current.changes(probe)
    val settled = dirty - moving
    var movedMessages = 0
    blocks = blocks.map { block ->
      val sameAppearance = block.snapshot != null && current.regionSimilar(block.snapshot, block.rect)
      if (sameAppearance) block.copy(verifiedAt = now, missed = 0)
      else {
        movedMessages++
        block
      }
    }
    val unstable = dirty.size >= 34 && moving.size >= 34 && (blocks.isEmpty() || movedMessages > 0)
    unreliableSince = if (unstable) unreliableSince ?: now else null
    val fullAllowed = lastFullAt == Long.MIN_VALUE || now - lastFullAt >= PhoneScreen.FULL_SCAN_SPACING_MS
    if (fullAllowed && unreliableSince?.let { now - it >= PhoneScreen.FULL_SCAN_SPACING_MS } == true) {
      return PhoneScreen.Scan(current, emptyList())
    }
    if (settled.isEmpty()) return null
    // A cropped handset is already the smallest safe region. Read it as
    // soon as scrolling settles, without waiting for the full-screen budget.
    if (handset && moving.size <= dirty.size/5) return PhoneScreen.Scan(current,emptyList())
    val regions = mutableListOf<FrameRect>()
    for (tile in settled) {
      var region = PhoneSignature.tileBounds(tile).expandSmart(.047, .019)
      for (block in blocks) {
        if (region.intersectsSmart(block.rect)) region = region.union(block.rect.expandSmart(.016, .012))
      }
      while (true) {
        val other = regions.firstOrNull(region::intersectsSmart) ?: break
        region = region.union(other)
        regions.remove(other)
      }
      regions.add(region)
    }
    val full = settled.size >= 34 || regions.size > 3 || regions.sumOf { it.w * it.h } > .46
    return if (!full) PhoneScreen.Scan(current, regions)
    else if (fullAllowed) PhoneScreen.Scan(current, emptyList())
    else null
  }

  /**
   * Filters out OCR detections that are actually echoes of our own currently displayed translated
   * overlay text (prevents infinite OCR -> translate -> overlay -> OCR feedback loops).
   */
  fun isSelfOverlayEcho(detection: DetectedText, activeOverlays: List<Pair<String, FrameRect>>): Boolean {
    if (activeOverlays.isEmpty()) return false
    val incomingCanon = SmartTextMatcher.canonicalKey(detection.text)
    if (incomingCanon.isEmpty()) return false
    // Never drop an OCR detection that matches an active original source block (e.g. loanwords/proper nouns).
    if (blocks.any { SmartTextMatcher.areEquivalent(it.source, detection.text) }) return false
    for ((overlayText, overlayRect) in activeOverlays) {
      val overlayCanon = SmartTextMatcher.canonicalKey(overlayText)
      if (overlayCanon.isEmpty()) continue
      val samePosition = detection.rect.overlap(overlayRect) > 0.28 || detection.rect.distance(overlayRect) < 0.06
      val sameText = incomingCanon == overlayCanon || SmartTextMatcher.areEquivalent(overlayText, detection.text)
      if (sameText && (samePosition || incomingCanon.length >= 10)) return true
      // Also guard when OCR reads a partial slice of a long translated overlay right inside its rect.
      if (samePosition && incomingCanon.length >= 6 &&
        (overlayCanon.contains(incomingCanon) || incomingCanon.contains(overlayCanon))
      ) {
        return true
      }
    }
    return false
  }

  /**
   * Observes OCR detections for either a Remote Play `PhoneScreen.Scan` (`scan != null`)
   * or a full on-device screen capture (`scan == null`).
   */
  fun observe(
    scan: PhoneScreen.Scan?,
    detections: List<DetectedText>,
    now: Long,
    cacheLookup: (String) -> String? = { null },
    activeOverlays: List<Pair<String, FrameRect>> = emptyList(),
  ) {
    val overlaysForEchoGuard = activeOverlays.filter { (overlayText, _) ->
      blocks.none { SmartTextMatcher.areEquivalent(it.source, overlayText) }
    }
    val filteredDetections = detections
      .mapNotNull { det ->
        val clean = SmartTextMatcher.normalizeDisplay(det.text)
        if (clean.length < 2 || !clean.any(Char::isLetter)) null
        else det.copy(text = clean)
      }
      .filterNot { det -> isSelfOverlayEcho(det, overlaysForEchoGuard) }

    // Deduplicate overlapping equivalent detections within the same OCR frame.
    val deduped = mutableListOf<DetectedText>()
    for (det in filteredDetections) {
      val dupIdx = deduped.indexOfFirst { existing ->
        existing.rect.overlap(det.rect) > 0.50 && SmartTextMatcher.areEquivalent(existing.text, det.text)
      }
      if (dupIdx < 0) deduped.add(det)
      else if (det.text.length > deduped[dupIdx].text.length) deduped[dupIdx] = det
    }
    // An audit of the very same rows is evidence of visibility only.
    // Keep the original boxes and paint even if bubble contrast fluctuated.
    if (stableChat && (scan == null || scan.full) && blocks.isNotEmpty() &&
      deduped.size == blocks.size && blocks.indices.all { i ->
        val row = deduped[i]
        val old = blocks[i]
        old.source == row.text && abs(old.rect.y-row.rect.y)<.012 &&
          abs(old.rect.cx-row.rect.cx)<.025 && abs(old.rect.h-row.rect.h)<.018
      }) {
      blocks = blocks.map { it.copy(verifiedAt=now, missed=0, snapshot=scan?.image ?: it.snapshot,
        translated=it.translated ?: cacheLookup(it.source)) }
      if (scan != null) {
        reference = scan.image
        lastFullAt = now
        unreliableSince = null
      }
      return
    }
    if (stableChat) restoreRows(deduped, scan)
    val incoming = deduped.take(maxMessages)

    val (unaffected, reconsider) = if (scan == null || scan.full) {
      emptyList<Block>() to blocks
    } else {
      blocks.partition { !scan.covers(it.rect) }
    }

    val remaining = reconsider.toMutableSet()
    val matchedByContent = HashMap<Int, Block>()

    // Pass 1: Match by semantic equivalence (tolerates OCR jitter, small drift, AND vertical scroll).
    incoming.flatMapIndexed { index, det ->
      reconsider.mapNotNull { old ->
        if (!sameMessage(old.source, det.text)) return@mapNotNull null
        val oldSide = old.bubble?.lane ?: Lane.UNKNOWN
        val side = det.bubble?.lane ?: Lane.UNKNOWN
        if (!stableChat && oldSide != Lane.UNKNOWN && side != Lane.UNKNOWN && side != oldSide) return@mapNotNull null
        val distance = old.rect.distance(det.rect)
        val sameLane = abs(old.rect.cx - det.rect.cx) <= maxOf(.065, minOf(old.rect.w, det.rect.w) * .40)
        val verticalScroll = sameLane && abs(old.rect.cy - det.rect.cy) <= 0.42
        val exactCanon = old.canonicalKey == SmartTextMatcher.canonicalKey(det.text)
        if (distance < 0.18 || verticalScroll || (exactCanon && (distance < 0.35 || (stableChat && sameLane)))) {
          Match(index, old, distance + if (exactCanon) 0.0 else 0.08)
        } else null
      }
    }.sortedBy { it.score }.forEach { match ->
      if (match.index !in matchedByContent && remaining.remove(match.old)) {
        matchedByContent[match.index] = match.old
      }
    }

    // Pass 2: In-place content change at the exact same screen location keeps stable slot ID,
    // bumps generation (invalidating delayed translations for old text), and looks up cache first.
    // In the same scan a row can change AND move with the conversation.
    // Use a common offset only when two or more unchanged neighbours agree.
    // This reuses a slot, never the previous text or its translation.
    val offsets = if (stableChat && remaining.isNotEmpty() && matchedByContent.size >= 2)
      matchedByContent.map { (i,old) -> incoming[i].rect.cy - old.rect.cy }.sorted()
    else emptyList()
    val scroll = offsets.getOrNull(offsets.size/2)?.takeIf { delta ->
      abs(delta) >= .012 && offsets.count { abs(it-delta) <= .012 } > offsets.size/2
    } ?: 0.0
    val matchedInPlace = HashMap<Int, Block>()
    incoming.forEachIndexed { index, det ->
      if (index in matchedByContent) return@forEachIndexed
      if (scroll != 0.0 && (det.rect.y - scroll < 0.0 || det.rect.bottom - scroll > 1.0)) return@forEachIndexed
      val slot = if (scroll == 0.0) det.rect else det.rect.copy(y = det.rect.y - scroll)
      val sameSlot = remaining
        .filter { old -> old.rect.overlap(slot) > 0.55 && old.rect.distance(slot) < 0.055 }
        .minByOrNull { old -> old.rect.distance(slot) }
      if (sameSlot != null && remaining.remove(sameSlot)) {
        matchedInPlace[index] = sameSlot
      }
    }

    val next = unaffected.toMutableList()
    for ((index, det) in incoming.withIndex()) {
      if (next.size >= maxMessages) break
      val canon = SmartTextMatcher.canonicalKey(det.text)
      val contentMatch = matchedByContent[index]
      if (contentMatch != null) {
        val smoothedRect = when {
          stableChat && abs(contentMatch.rect.y - det.rect.y) < .012 &&
            abs(contentMatch.rect.cx - det.rect.cx) < .025 -> contentMatch.rect
          stableChat -> det.rect
          det.bubble != null && abs(contentMatch.rect.cy - det.rect.cy) > .004 -> det.rect
          else -> smoothRect(contentMatch.rect, det.rect)
        }
        val cachedOrExisting = contentMatch.translated ?: cacheLookup(det.text)
        next.add(
          contentMatch.copy(
            rect = smoothedRect,
            bubble = if (stableChat) contentMatch.bubble else det.bubble?.let { b ->
              val previous = contentMatch.bubble
              val side = if (b.lane == Lane.UNKNOWN) previous?.lane ?: Lane.UNKNOWN else b.lane
              // Freeze small decoder colour fluctuations against the last published swatch.
              val color = if (previous != null && similarPaint(previous.rgb, b.rgb)) previous.rgb else b.rgb
              b.copy(lane = side, rgb = color)
            },
            verifiedAt = now,
            missed = 0,
            translated = cachedOrExisting,
            snapshot = scan?.image ?: contentMatch.snapshot,
          ),
        )
        continue
      }

      val inPlace = matchedInPlace[index]
      val cached = cacheLookup(det.text)
      if (inPlace != null) {
        next.add(
          Block(
            id = inPlace.id,
            source = det.text,
            canonicalKey = canon,
            rect = det.rect,
            bubble = det.bubble,
            verifiedAt = now,
            generation = ++nextGeneration,
            translated = cached,
            missed = 0,
            snapshot = scan?.image,
          ),
        )
      } else {
        next.add(
          Block(
            id = ++nextId,
            source = det.text,
            canonicalKey = canon,
            rect = det.rect,
            bubble = det.bubble,
            verifiedAt = now,
            generation = ++nextGeneration,
            translated = cached,
            missed = 0,
            snapshot = scan?.image,
          ),
        )
      }
    }

    // Pass 3: Keep unmatched blocks briefly during transient OCR misses if region looks intact
    // and nothing overwrote their spot; otherwise remove them promptly.
    for (old in remaining) {
      if (next.size >= maxMessages) break
      val overwritten = incoming.any { it.rect.overlap(old.rect) > 0.45 }
      if (overwritten) continue
      if ((stableChat || old.bubble != null) && matchedByContent.any { (index, before) ->
          (stableChat || before.bubble != null) && abs(before.rect.cy - incoming[index].rect.cy) > .02
        }) continue
      val samePixels = scan != null && old.snapshot != null && scan.image.regionSimilar(old.snapshot, old.rect)
      if (stableChat && samePixels && old.translated != null && scan?.image?.regionKey(old.rect) == old.snapshot?.regionKey(old.rect)) {
        next.add(old.copy(verifiedAt = now, missed = 0))
      } else if (stableChat && samePixels && old.missed == 0) {
        next.add(old.copy(verifiedAt = now, missed = 1))
      } else if (samePixels && old.missed == 0 && scan?.full == false) {
        next.add(old.copy(verifiedAt = now, missed = 0))
      } else if (old.missed + 1 < maxMissedScans && now - old.verifiedAt < missGraceMs) {
        next.add(old.copy(missed = old.missed + 1))
      }
    }

    blocks = next.sortedBy { it.id }
    if (scan != null) {
      reference = if (scan.full) scan.image else reference?.patch(scan.image, scan.regions) ?: scan.image
      if (scan.full) {
        lastFullAt = now
        unreliableSince = null
      }
    }
  }

  /** Applies cached translations to any untranslated visible block. */
  fun applyCachedTranslations(lookup: (String) -> String?) {
    blocks = blocks.map { block ->
      if (block.translated == null) block.copy(translated = lookup(block.source)) else block
    }
  }

  /**
   * Safe asynchronous translation delivery: only updates blocks matching BOTH `blockId` + `generation`
   * OR equivalent canonical key when untranslated, preventing delayed responses from landing in wrong boxes.
   */
  fun applyDelayedTranslation(blockId: Long, generation: Long, source: String, translated: String): Boolean {
    var applied = false
    blocks = blocks.map { block ->
      val exactTarget = block.id == blockId && block.generation == generation
      val equivalentUntranslated = block.translated == null && SmartTextMatcher.areEquivalent(block.source, source)
      if (exactTarget || equivalentUntranslated) {
        applied = true
        block.copy(translated = translated)
      } else block
    }
    return applied
  }

  fun clearTranslations() {
    blocks = blocks.map { it.copy(translated = null, generation = ++nextGeneration) }
  }

  fun clear() {
    blocks = emptyList()
    reference = null
    previousProbe = null
    lastFullAt = Long.MIN_VALUE
    unreliableSince = null
    nextGeneration++
  }

  /**
   * Dead-zone box stabilization: tiny OCR box size/position trembles (< 1.2%) are absorbed completely
   * so boxes stay rock-steady; real scrolling or layout shifts track immediately.
   */
  private fun similarPaint(a: Int, b: Int) =
    abs((a and 255) - (b and 255)) <= 8 &&
    abs(((a shr 8) and 255) - ((b shr 8) and 255)) <= 8 &&
    abs(((a shr 16) and 255) - ((b shr 16) and 255)) <= 8

  private fun smoothRect(old: FrameRect, incoming: FrameRect): FrameRect {
    val dx = abs(old.x - incoming.x)
    val dy = abs(old.y - incoming.y)
    val dw = abs(old.w - incoming.w)
    val dh = abs(old.h - incoming.h)
    if (dx < 0.012 && dy < 0.012 && dw < 0.014 && dh < 0.012) return old
    return old.follow(incoming)
  }
}

private fun FrameRect.expandSmart(xPad: Double, yPad: Double): FrameRect {
  val left = (x - xPad).coerceAtLeast(0.0)
  val top = (y - yPad).coerceAtLeast(0.0)
  return FrameRect(left, top, (right + xPad).coerceAtMost(1.0) - left, (bottom + yPad).coerceAtMost(1.0) - top)
}

private fun FrameRect.intersectsSmart(other: FrameRect) =
  x < other.right && right > other.x && y < other.bottom && bottom > other.y
