package expo.modules.ps5translator.core

import java.util.Locale
import kotlin.math.abs

/**
 * Smart OCR text normalization, semantic-safe similarity matching, and OCR-jitter detection.
 * Pure JVM (zero Android imports) so it runs identically in Android and desktop JVM benchmarks.
 */
internal object SmartTextMatcher {
  private val edgeNoise = Regex("^[\\s|¦~^_■□◯•·]+|[\\s|¦~^_■□◯•·]+$")
  private val numberPattern = Regex("\\d+(?:[.,:]\\d+)*")
  private val wordPattern = Regex("[\\p{L}\\p{N}]+(?:'[\\p{L}]+)?")
  private val speakerPattern = Regex("^([\\p{L}][\\p{L}0-9 .'-]{0,22}):\\s+(.+)$")

  private val polarityWords = setOf(
    "no", "not", "never", "none", "nothing", "nobody", "nowhere", "neither", "nor", "without",
    "don't", "dont", "doesn't", "doesnt", "didn't", "didnt", "can't", "cant", "cannot",
    "won't", "wont", "wouldn't", "wouldnt", "shouldn't", "shouldnt", "couldn't", "couldnt",
    "isn't", "isnt", "aren't", "arent", "wasn't", "wasnt", "weren't", "werent",
    "haven't", "havent", "hasn't", "hasnt", "hadn't", "hadnt",
    "yes", "stop", "go", "left", "right", "up", "down", "open", "close", "closed",
    "kill", "save", "run", "wait", "stay", "leave", "alive", "dead", "win", "lose",
    "true", "false", "on", "off", "in", "out", "here", "there", "east", "west", "north", "south",
  )

  /** Preserves readable text while stripping border OCR glyphs and normalizing whitespace/quotes. */
  fun normalizeDisplay(raw: String): String {
    val lines = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
      .map { cleanOcr(it).replace(edgeNoise, "").trim() }
      .filter { it.isNotEmpty() }
    return lines.joinToString("\n")
  }

  /**
   * Canonical key tolerant to case, whitespace, and non-semantic punctuation jitter while preserving
   * words, contractions, and numbers.
   */
  fun canonicalKey(raw: String): String {
    val cleaned = normalizeDisplay(raw).lowercase(Locale.ROOT)
    if (cleaned.isEmpty()) return ""
    val tokens = wordPattern.findAll(cleaned).map { it.value }.toList()
    // Preserve numeric separators and signs in cache keys (1.5, 1:5 and -15 differ).
    if (cleaned.any(Char::isDigit)) return cleaned.trimEnd('.', '!', '?', ',')
    return if (tokens.isEmpty()) cleaned else tokens.joinToString(" ")
  }

  /**
   * Visual OCR-confusion skeleton for fast cache indexing (e.g., rn->m, cl->d, vv->w, I/l/| folds
   * inside alphabetic words). Never alters standalone numbers.
   */
  fun ocrSkeleton(raw: String): String {
    val tokens = wordPattern.findAll(normalizeDisplay(raw).lowercase(Locale.ROOT)).map { it.value }.toList()
    if (tokens.isEmpty()) return canonicalKey(raw)
    return tokens.joinToString(" ") { token ->
      if (token.any(Char::isDigit) && token.none(Char::isLetter)) token
      else foldVisualConfusions(token)
    }
  }

  /**
   * Returns true iff [a] and [b] represent the same underlying text up to minor OCR noise,
   * punctuation, whitespace, or casing — NEVER ignoring numbers, negations, speaker changes,
   * multi-line substitutions, or meaning-changing word edits.
   */
  fun areEquivalent(a: String, b: String): Boolean {
    val na = normalizeDisplay(a)
    val nb = normalizeDisplay(b)
    if (na.isEmpty() || nb.isEmpty()) return na == nb
    if (na == nb) return true

    // Guard 1: Multi-line subtitles must match line-by-line when both contain line breaks
    // so a changed second line is never hidden behind a shared first line.
    val linesA = na.split('\n')
    val linesB = nb.split('\n')
    if (linesA.size > 1 && linesB.size > 1) {
      if (linesA.size != linesB.size) {
        // Only treat line-wrap re-splitting of the exact same words as equivalent.
        if (canonicalKey(na) != canonicalKey(nb)) return false
      } else {
        for (i in linesA.indices) {
          if (!areSingleLineEquivalent(linesA[i], linesB[i])) return false
        }
        return true
      }
    }
    return areSingleLineEquivalent(na.replace('\n', ' '), nb.replace('\n', ' '))
  }

  private fun areSingleLineEquivalent(a: String, b: String): Boolean {
    // Guard 2: Speaker prefix changes (e.g. "Kratos: Run!" vs "Atreus: Run!") are real changes.
    val speakerA = speakerPattern.matchEntire(a)
    val speakerB = speakerPattern.matchEntire(b)
    if (speakerA != null || speakerB != null) {
      if (speakerA == null || speakerB == null) {
        // Missing/added speaker label is a real change unless body itself is empty.
        return false
      }
      val nameA = canonicalKey(speakerA.groupValues[1])
      val nameB = canonicalKey(speakerB.groupValues[1])
      if (nameA != nameB && !isMinorOcrWordJitter(nameA, nameB)) return false
      return areSingleLineEquivalent(speakerA.groupValues[2], speakerB.groupValues[2])
    }

    val ca = canonicalKey(a)
    val cb = canonicalKey(b)
    if (ca == cb) return true
    if (a.any(Char::isDigit) || b.any(Char::isDigit)) return false
    if (ca.isEmpty() || cb.isEmpty()) return false

    // Guard 3: Numeric tokens must match identically.
    if (extractNumbers(a) != extractNumbers(b)) return false

    val wordsA = ca.split(' ')
    val wordsB = cb.split(' ')

    // Guard 4: Negation and polarity words must match identically.
    if (extractPolarity(wordsA) != extractPolarity(wordsB)) return false

    // Guard 5: Very short texts require exact canonical equality (case/punctuation only).
    val maxLen = maxOf(ca.length, cb.length)
    if (maxLen <= 5 || (wordsA.size == 1 && wordsB.size == 1 && maxLen <= 6)) {
      return isVisualConfusionOnly(ca, cb)
    }

    // Fast path: pure visual OCR-confusion equivalence (e.g. rn<->m, l<->I, cl<->d).
    if (wordsA.size == wordsB.size && wordsA.indices.all { i ->
        wordsA[i] == wordsB[i] || isMinorOcrWordJitter(wordsA[i], wordsB[i])
      }
    ) {
      val diffWords = wordsA.indices.count { wordsA[it] != wordsB[it] }
      val allowedDiffWords = when {
        wordsA.size <= 3 -> 1
        wordsA.size <= 8 -> 2
        else -> maxOf(2, wordsA.size / 4)
      }
      if (diffWords <= allowedDiffWords) return true
    }

    // Check word-split/merge OCR glitches (e.g. "to day" vs "today", "in to" vs "into") on longer text.
    if (maxLen >= 16 && ca.replace(" ", "") == cb.replace(" ", "")) return true

    // Bounded Levenshtein + token-level verification for medium and long texts.
    if (maxLen < 16) return false
    val maxEdits = when {
      maxLen <= 45 -> 2
      else -> (maxLen * 0.06).toInt().coerceIn(2, 5)
    }
    val dist = levenshteinBounded(ca, cb, maxEdits)
    if (dist > maxEdits) return false
    val similarity = 1.0 - dist.toDouble() / maxLen.toDouble()
    val minSimilarity = if (maxLen <= 45) 0.90 else 0.91
    if (similarity < minSimilarity) return false

    // Even when overall similarity is high, verify individual changed words are plausible OCR typos
    // and NOT real distinct short words (e.g., "The room is cold." vs "The room is gold.").
    if (wordsA.size != wordsB.size) {
      // Allow at most 1 word count delta (e.g. accidental space inside a word) if edit distance <= 2.
      return abs(wordsA.size - wordsB.size) == 1 && dist <= 2 && maxLen >= 20
    }
    var changedWords = 0
    for (i in wordsA.indices) {
      if (wordsA[i] == wordsB[i]) continue
      changedWords++
      if (!isMinorOcrWordJitter(wordsA[i], wordsB[i])) return false
    }
    return changedWords <= maxOf(1, wordsA.size / 5)
  }

  /**
   * Returns true if two single words differ ONLY by a plausible OCR glitch (never conflating
   * short distinct English words like cold/gold, light/night, wide/side).
   */
  internal fun isMinorOcrWordJitter(w1: String, w2: String): Boolean {
    if (w1 == w2) return true
    if (w1.isEmpty() || w2.isEmpty()) return false
    if (w1 in polarityWords || w2 in polarityWords) return false
    if (w1.any(Char::isDigit) || w2.any(Char::isDigit)) return false

    if (isVisualConfusionOnly(w1, w2)) return true

    // For general single-char OCR typos (like lantern/lanterh or tonight/toniqht):
    // require word length >= 5 and do NOT allow different first characters unless visually confusable.
    val maxLen = maxOf(w1.length, w2.length)
    if (maxLen < 5) return false
    if (w1[0] != w2[0] && !isConfusableCharPair(w1[0], w2[0])) return false
    val dist = levenshteinBounded(w1, w2, 2)
    return if (maxLen <= 7) dist <= 1 else dist <= 2
  }

  private fun isVisualConfusionOnly(w1: String, w2: String): Boolean {
    if (w1 == w2) return true
    if (w1.length >= 4 && w2.length >= 4 && foldVisualConfusions(w1) == foldVisualConfusions(w2)) return true
    if (w1.length != w2.length || w1.length < 4) return false
    var diffs = 0
    for (i in w1.indices) {
      if (w1[i] == w2[i]) continue
      if (!isConfusableCharPair(w1[i], w2[i])) return false
      diffs++
      if (diffs > 1) return false
    }
    return diffs == 1
  }

  private fun foldVisualConfusions(word: String): String = word
    .replace("rn", "m")
    .replace("cl", "d")
    .replace("vv", "w")
    .replace("ii", "u")

  private fun isConfusableCharPair(a: Char, b: Char): Boolean {
    val x = minOf(a, b)
    val y = maxOf(a, b)
    return (x == 'i' && y == 'l') ||
      (x == 'h' && y == 'n') ||
      (x == 'c' && y == 'e') ||
      (x == 'g' && y == 'q') ||
      (x == 'o' && y == 'q') ||
      (x == 'f' && y == 't')
  }

  private fun extractNumbers(raw: String): List<String> =
    numberPattern.findAll(raw).map { it.value.replace(',', '.') }.toList()

  private fun extractPolarity(words: List<String>): List<String> =
    words.filter { it in polarityWords }

  /** Bounded Levenshtein distance; returns `limit + 1` early if distance exceeds [limit]. */
  fun levenshteinBounded(a: String, b: String, limit: Int): Int {
    if (a == b) return 0
    val n = a.length
    val m = b.length
    if (abs(n - m) > limit) return limit + 1
    if (n == 0) return m
    if (m == 0) return n
    var prev = IntArray(m + 1) { it }
    var curr = IntArray(m + 1)
    for (i in 1..n) {
      curr[0] = i
      var rowMin = curr[0]
      val ca = a[i - 1]
      for (j in 1..m) {
        val cost = if (ca == b[j - 1]) 0 else 1
        val v = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
        curr[j] = v
        if (v < rowMin) rowMin = v
      }
      if (rowMin > limit) return limit + 1
      val tmp = prev
      prev = curr
      curr = tmp
    }
    return prev[m]
  }

  fun similarity(a: String, b: String): Double {
    val ca = canonicalKey(a)
    val cb = canonicalKey(b)
    val maxLen = maxOf(ca.length, cb.length)
    if (maxLen == 0) return 1.0
    val d = levenshteinBounded(ca, cb, maxLen)
    return (1.0 - d.toDouble() / maxLen.toDouble()).coerceIn(0.0, 1.0)
  }
}
