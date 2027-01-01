package expo.modules.ps5translator.core

internal object GtaMatch {
  private val space = Regex("\\s+")
  fun clean(s: String) = s.trim().replace(space, " ")
  fun visual(s: String) = clean(s).lowercase().replace('’', '\'').replace('‘', '\'')
    .replace('l', 'i').replace("rn", "m").trimEnd('.', ',', '!', '?')

  // Mirrors the offline generator in tools/gta/aliases.py. Never strip '?' or decimal separators.
  private val separators = Regex("""[.,](?![0-9])|(?<=[A-Za-z])[.,](?=[0-9])""")
  // Input is already cleanOcr. Never use this key as the text sent for translation.
  fun packageKey(cleanSource: String): String {
    val s = cleanSource.trimEnd('.', ',').lowercase()
    if ('.' !in s && ',' !in s) return s
    return clean(separators.replace(s, " "))
  }

  // Called only inside a package-key bucket, so different decimal amounts cannot compete.
  // Prefer the spelling that differs only by period/comma placement over a shorter fragment.
  fun punctuationDistance(a: String, b: String): Int {
    if (a.length != b.length) return Int.MAX_VALUE
    var cost = 0
    for (i in a.indices) {
      if (a[i].equals(b[i],ignoreCase=true)) continue
      if (a[i] !in ".," || b[i] !in ".,") return Int.MAX_VALUE
      cost++
    }
    return cost
  }

  private val commas = Regex("(?<=[a-z]),(?= )")
  private val suffix = Regex("""\b(?:(you|they)'(re)|(i|you|we|they|should|would|could)'(ve)|(do|does|did|is|are|was|were|have|has|had|should|would|could)n'(t))\b""")
  fun aliasKey(cleanSource: String): String {
    var s = cleanSource.lowercase()
    if (s.length >= 12 && s.none(Char::isDigit)) {
      if (',' in s) s = commas.replace(s, "")
      if ('\'' in s) s = suffix.replace(s) { it.value.replace("'", "") }
      if ('?' !in s) s = s.trimEnd('.', ',', '!')
    }
    return s
  }

  private val garbage = Regex("""[|¦�~_]|[a-zA-Z]\d+[a-zA-Z]|[a-z][A-Z][a-z][A-Z]|[!?.]{5}|(?:\b[a-zA-Z] ){4}""")
  fun learnable(source: String, tr: String): Boolean {
    if (source.length !in 3..800 || tr.length !in 1..1199 || source.count(Char::isLetter) < 3 ||
      source.endsWith("...") || source.endsWith("…") || source.endsWith("-") ||
      source.any { it.isISOControl() } || garbage.containsMatchIn(source) ||
      tr.contains('�') || "://" in source || '@' in source || source.equals(tr,true)) return false
    return TranslationQuality.usable(source,tr)
  }

  // Index collisions are candidates only. Refuse competing outputs and short fuzzy matches.
  fun select(source: String, rows: List<Pair<String,String>>): String? {
    if (rows.isEmpty() || rows.size > 8 || source.length < 15 || source.any(Char::isDigit)) return null
    val target = rows.map { it.second }.distinct().singleOrNull() ?: return null
    val candidate = rows.singleOrNull()?.first ?: return null
    if (('?' in source) != ('?' in candidate)) return null
    if (visual(candidate) != visual(source) || !SmartTextMatcher.areEquivalent(source,candidate)) return null
    if (source.substringBefore(':', "") != candidate.substringBefore(':', "")) return null
    val a = source.lowercase().trimEnd('.', ',', '!', '?').split(' ')
    val b = candidate.lowercase().trimEnd('.', ',', '!', '?').split(' ')
    if (a.size != b.size || a.indices.count { a[it] != b[it] } > 1) return null
    return target.takeIf { TranslationQuality.usable(source, it) }
  }
}
