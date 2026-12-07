package expo.modules.ps5translator.core

import kotlin.math.abs

/**
 * Smart full-screen block tracker using semantic-safe OCR equivalence, micro-jitter dead-zones,
 * and brief static-region miss tolerance while preserving all full-screen layout & scene-change rules.
 */
internal class SmartOverlayTracker(private val maxMissedStatic: Int = 2) {
  internal data class Item(
    val id: Long,
    val text: String,
    val canonicalKey: String,
    val rect: FrameRect,
    val seenAt: Long,
    val generation: Long,
    val missed: Int = 0,
    val partial: Boolean = false,
  )

  private data class Detection(val block: DetectedText, val canonical: String)
  private data class Match(val index: Int, val item: Item, val score: Double)

  private var nextId = 0L
  private var nextGeneration = 0L
  private val items = LinkedHashMap<Long, Item>()

  fun observe(
    blocks: List<DetectedText>,
    now: Long,
    ttl: Long,
    sceneChanged: Boolean = false,
    changedAt: (FrameRect) -> Boolean = { false },
  ) {
    alive(now, ttl)
    val remaining = items.values.toMutableList()
    val incoming = blocks.take(24).mapNotNull { block ->
      val clean = SmartTextMatcher.normalizeDisplay(block.text)
      if (clean.isEmpty()) null
      else Detection(block.copy(text = clean), SmartTextMatcher.canonicalKey(clean))
    }
    val matched = HashMap<Int, Item>()

    // Pass 1: Closest semantically equivalent occurrences keep their ID and existing translation key.
    incoming.flatMapIndexed { i, det ->
      remaining.mapNotNull { old ->
        if (!SmartTextMatcher.areEquivalent(old.text, det.block.text)) return@mapNotNull null
        val distance = old.rect.distance(det.block.rect)
        val rect = det.block.rect
        val movedWithinColumn = !sceneChanged && abs(old.rect.cx - rect.cx) < .045 && abs(old.rect.y - rect.y) < .26
        val exactCanon = old.canonicalKey == det.canonical
        if (distance < .16 || movedWithinColumn) {
          Match(i, old, distance + if (exactCanon) 0.0 else 0.05)
        } else null
      }
    }.sortedBy { it.score }.forEach { match ->
      if (match.index !in matched && remaining.remove(match.item)) matched[match.index] = match.item
    }

    val movingColumns = matched.mapNotNull { (index, old) ->
      old.rect.takeIf { abs(it.y - incoming[index].block.rect.y) > .045 }
    }

    val next = LinkedHashMap<Long, Item>()
    for ((index, det) in incoming.withIndex()) {
      val (block, canon) = det
      val semanticMatch = matched[index]
      if (semanticMatch != null) {
        val rect = smoothRect(semanticMatch.rect, block.rect)
        next[semanticMatch.id] = semanticMatch.copy(rect = rect, seenAt = now, missed = 0, partial = false)
        continue
      }

      val previous = remaining.takeUnless { sceneChanged }
        .orEmpty()
        .filter { it.rect.distance(block.rect) < .045 && it.rect.overlap(block.rect) > .58 }
        .minByOrNull { it.rect.distance(block.rect) }
        ?.also(remaining::remove)

      val id = previous?.id ?: ++nextId
      if (previous != null && !previous.partial && canon.length >= 12 &&
        previous.rect.overlap(block.rect) > .75 &&
        (previous.canonicalKey.startsWith("$canon ") || previous.canonicalKey.endsWith(" $canon"))
      ) {
        next[id] = previous.copy(rect = smoothRect(previous.rect, block.rect), seenAt = now, missed = 0, partial = true)
      } else {
        next[id] = Item(id, block.text, canon, block.rect, now, ++nextGeneration)
      }
    }

    for (old in remaining) {
      if (next.size >= 24) break
      if (!sceneChanged && old.missed < maxMissedStatic && !changedAt(old.rect) &&
        movingColumns.none { abs(it.cx - old.rect.cx) < .12 } &&
        incoming.none { it.block.rect.overlap(old.rect) > .46 }
      ) {
        next[old.id] = old.copy(missed = old.missed + 1)
      }
    }

    items.clear()
    items.putAll(next)
  }

  fun alive(now: Long, ttl: Long): List<Item> {
    items.values.removeAll { now - it.seenAt >= ttl }
    return items.values.toList()
  }

  fun seenInLatestFrame(item: Item) = item.missed == 0

  fun clear() {
    items.clear()
    nextGeneration++
  }

  private fun smoothRect(old: FrameRect, incoming: FrameRect): FrameRect {
    val dx = abs(old.x - incoming.x)
    val dy = abs(old.y - incoming.y)
    val dw = abs(old.w - incoming.w)
    val dh = abs(old.h - incoming.h)
    if (dx < 0.010 && dy < 0.010 && dw < 0.012 && dh < 0.010) return old
    return old.follow(incoming)
  }
}
