package expo.modules.ps5translator.core

internal object GtaMatch {
  private val space = Regex("\\s+")
  fun clean(s: String) = s.trim().replace(space, " ")
  fun visual(s: String) = clean(s).lowercase().replace('’', '\'').replace('‘', '\'')
    .replace('l', 'i').replace("rn", "m").trimEnd('.', ',', '!', '?')

  // Index collisions are candidates only. Refuse competing outputs and short fuzzy matches.
  fun select(source: String, rows: List<Pair<String,String>>): String? {
    if (rows.isEmpty() || rows.size > 8 || source.length < 15 || source.any(Char::isDigit)) return null
    val target = rows.map { it.second }.distinct().singleOrNull() ?: return null
    val candidate = rows.singleOrNull()?.first ?: return null
    if (visual(candidate) != visual(source) || !SmartTextMatcher.areEquivalent(source,candidate)) return null
    if (source.substringBefore(':', "") != candidate.substringBefore(':', "")) return null
    val a = source.lowercase().trimEnd('.', ',', '!', '?').split(' ')
    val b = candidate.lowercase().trimEnd('.', ',', '!', '?').split(' ')
    if (a.size != b.size || a.indices.count { a[it] != b[it] } > 1) return null
    return target.takeIf { TranslationQuality.usable(source, it) }
  }
}
