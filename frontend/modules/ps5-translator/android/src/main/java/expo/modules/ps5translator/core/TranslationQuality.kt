package expo.modules.ps5translator.core

/** Treat verbatim English dialogue as a miss, retaining names, codes and protected terms. */
internal object TranslationQuality {
  private val word = Regex("[A-Za-z]+(?:'[A-Za-z]+)?")
  private val signals = setOf("the", "a", "an", "this", "that", "these", "is", "it", "are", "was", "were",
    "you", "your", "we", "they", "he", "she", "i", "i'm", "i'll", "it's", "don't", "can't", "let's",
    "my", "me", "us", "to", "and", "of", "in", "on", "for", "from", "with", "at", "here", "there",
    "go", "get", "wait", "help", "run", "stop", "open", "close", "save", "follow", "hello", "yes", "no",
    "reload", "checkpoint", "quest", "respawn", "ammo", "inventory", "travel", "skip", "continue",
    "come", "look", "find", "take", "leave", "stay", "please", "thank", "thanks", "what", "how", "where")

  fun usable(source: String, result: String, glossary: GameGlossary? = null): Boolean {
    if (result.isBlank()) return false
    if (result.trim().equals("null", true) && !source.trim().equals("null",true)) return false
    if (word.findAll(source).any() && result.none(Char::isLetter) && glossary?.split(source)?.any { it.protected } != true) return false
    if (!cleanOcr(source).trimEnd('.', '!', '?').equals(cleanOcr(result).trimEnd('.', '!', '?'), ignoreCase = true)) return true
    val plain = glossary?.split(source)?.filterNot { it.protected }?.joinToString(" ") { it.text } ?: source
    val words = word.findAll(plain).map { it.value }.toList()
    if (words.isEmpty() || plain.contains("://") || plain.contains('@')) return true
    if (words.size > 1 && words.all { it.first().isUpperCase() } &&
      words.none { it.lowercase() in signals }) return true
    return words.none { it.lowercase() in signals } && words.count { it.first().isLowerCase() } < 3
  }
}

internal class TranslationRetries {
  private val counts = mutableMapOf<String, Int>()
  private val deadlines = mutableMapOf<String, Long>()

  fun fail(key: String, now: Long, cloud: Boolean) {
    val count = (counts[key] ?: 0) + 1
    counts[key] = count
    deadlines[key] = when (count) {
      1 -> now + if (cloud) 900L else 350L
      2 -> now + if (cloud) 3000L else 1200L
      else -> Long.MAX_VALUE
    }
  }

  fun retain(keys: Set<String>) {
    counts.keys.retainAll(keys)
    deadlines.keys.retainAll(keys)
  }

  fun isRetry(key: String) = key in counts
  fun blocked(key: String, now: Long) = (deadlines[key] ?: 0L) > now
  fun next(now: Long) = deadlines.values.filter { it > now && it != Long.MAX_VALUE }.minOrNull()
  fun clear() = retain(emptySet())
}
