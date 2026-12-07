package expo.modules.ps5translator.core

/**
 * Context-scoped, memory-bounded LRU translation cache with O(1) canonical & OCR-skeleton indexing
 * plus bounded semantic-safe fuzzy lookup.
 */
internal data class TranslationCacheContext(
  val sourceLang: String = "en",
  val targetLang: String = "tr",
  val engine: String = "offline",
  val glossaryVersion: String = "",
  val gameId: String = "general",
  val generalArchive: Boolean = true,
  val shareEngines: Boolean = false,
) {
  val key: String = "$sourceLang|$targetLang|$engine|$glossaryVersion|$gameId|$generalArchive|$shareEngines"
}

internal data class SmartCacheStats(
  val hits: Long,
  val canonicalHits: Long,
  val fuzzyHits: Long,
  val misses: Long,
  val size: Int,
  val estimatedChars: Int,
) {
  val totalLookups: Long get() = hits + misses
  val hitRate: Double get() = if (totalLookups == 0L) 0.0 else hits.toDouble() / totalLookups.toDouble()
}

internal class SmartTranslationCache(
  private val maxEntries: Int = 512,
  private val maxTotalChars: Int = 160_000,
) {
  private data class Entry(
    val contextKey: String,
    val canonical: String,
    val skeleton: String,
    val source: String,
    val translated: String,
  ) {
    val charWeight: Int get() = source.length + translated.length + canonical.length + 32
  }

  private val entries = LinkedHashMap<String, Entry>(128, 0.75f, true)
  private val skeletonIndex = HashMap<String, LinkedHashSet<String>>()
  private var totalChars = 0
  private var hits = 0L
  private var canonicalHits = 0L
  private var fuzzyHits = 0L
  private var misses = 0L

  fun lookup(context: TranslationCacheContext, rawSource: String): String? {
    val canonical = SmartTextMatcher.canonicalKey(rawSource)
    if (canonical.isEmpty()) {
      misses++
      return null
    }
    val primaryKey = "${context.key}|$canonical"
    entries[primaryKey]?.let { hit ->
      if (SmartTextMatcher.areEquivalent(hit.source, rawSource)) {
        hits++
        canonicalHits++
        return hit.translated
      }
    }

    val skeleton = SmartTextMatcher.ocrSkeleton(rawSource)
    val skelBucket = skeletonIndex["${context.key}|$skeleton"]
    if (skelBucket != null) {
      for (candidateKey in skelBucket) {
        val candidate = entries[candidateKey] ?: continue
        if (SmartTextMatcher.areEquivalent(candidate.source, rawSource)) {
          hits++
          fuzzyHits++
          return candidate.translated
        }
      }
    }

    // Bounded tail scan of the most recent entries in the same context for single-char OCR typos.
    if (canonical.length >= 12) {
      val snapshot = entries.values.toList()
      var inspected = 0
      for (i in snapshot.lastIndex downTo 0) {
        val candidate = snapshot[i]
        if (candidate.contextKey != context.key) continue
        if (++inspected > 32) break
        if (kotlin.math.abs(candidate.canonical.length - canonical.length) > 5) continue
        if (SmartTextMatcher.areEquivalent(candidate.source, rawSource)) {
          // Promote accessed entry in LRU order.
          entries["${candidate.contextKey}|${candidate.canonical}"]
          hits++
          fuzzyHits++
          return candidate.translated
        }
      }
    }

    misses++
    return null
  }

  fun put(context: TranslationCacheContext, rawSource: String, translated: String) {
    val cleanSource = SmartTextMatcher.normalizeDisplay(rawSource)
    val canonical = SmartTextMatcher.canonicalKey(cleanSource)
    val cleanTranslated = translated.trim()
    if (canonical.isEmpty() || cleanTranslated.isEmpty()) return

    val skeleton = SmartTextMatcher.ocrSkeleton(cleanSource)
    val primaryKey = "${context.key}|$canonical"
    entries.remove(primaryKey)?.let { old -> removeFromIndex(primaryKey, old) }

    val entry = Entry(context.key, canonical, skeleton, cleanSource, cleanTranslated)
    entries[primaryKey] = entry
    totalChars += entry.charWeight
    skeletonIndex.getOrPut("${context.key}|$skeleton") { LinkedHashSet() }.add(primaryKey)
    evictIfNeeded()
  }

  fun clear() {
    entries.clear()
    skeletonIndex.clear()
    totalChars = 0
  }

  fun clearContext(context: TranslationCacheContext) {
    val iter = entries.entries.iterator()
    while (iter.hasNext()) {
      val (k, v) = iter.next()
      if (v.contextKey == context.key) {
        iter.remove()
        removeFromIndex(k, v)
      }
    }
  }

  fun stats(): SmartCacheStats = SmartCacheStats(hits, canonicalHits, fuzzyHits, misses, entries.size, totalChars)

  private fun evictIfNeeded() {
    while (entries.size > maxEntries || (totalChars > maxTotalChars && entries.size > 1)) {
      val eldest = entries.entries.firstOrNull() ?: break
      entries.remove(eldest.key)
      removeFromIndex(eldest.key, eldest.value)
    }
  }

  private fun removeFromIndex(primaryKey: String, entry: Entry) {
    totalChars = (totalChars - entry.charWeight).coerceAtLeast(0)
    val skelKey = "${entry.contextKey}|${entry.skeleton}"
    skeletonIndex[skelKey]?.let { bucket ->
      bucket.remove(primaryKey)
      if (bucket.isEmpty()) skeletonIndex.remove(skelKey)
    }
  }
}
