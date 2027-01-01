package expo.modules.ps5translator

import expo.modules.ps5translator.core.FrameRect
import expo.modules.ps5translator.core.GlossaryEntry
import org.json.JSONObject

internal enum class TranslationMode { SUBTITLE, FULLSCREEN, PHONE }
internal enum class TranslationSystem { CLASSIC, SMART }

internal data class TranslationOptions(
  val mode: TranslationMode,
  val engine: EngineId,
  val region: SubtitleRegion,
  val exclusions: List<FrameRect>,
  val intervalMs: Long,
  val ttlMs: Long,
  val minimumMs: Long,
  val sensitivity: Double,
  val confirmations: Int,
  val glossary: List<GlossaryEntry>,
  val archive: ArchivePolicy,
  val cloudLimits: CloudLimits,
  val system: TranslationSystem = TranslationSystem.CLASSIC,
  val sourceLang: String = "en",
  val targetLang: String = "tr",
  val packageMode: Boolean = false,
  val packageGoogle: Boolean = false,
) {
  // A package is a source policy. Keep the existing Google adapter and billing path intact.
  val engineKey get() = if (packageMode) "package" else engine.key
  val cloudEnabled get() = engine == EngineId.GOOGLE_CLOUD && (!packageMode || packageGoogle)

  companion object {
    fun parse(json: String): TranslationOptions {
      require(json.length <= 32000) { "Çeviri ayarları çok uzun." }
      val doc = JSONObject(json)
      val packageMode = doc.optString("engine") == "package"
      val area = doc.optJSONObject("region")?.rect() ?: FrameRect(0.0, .72, 1.0, .28)
      val exclusions = doc.optJSONArray("exclusions")
      val glossary = doc.optJSONArray("glossary")
      val system = if (doc.optString("translationSystem") == "smart") {
        TranslationSystem.SMART
      } else {
        TranslationSystem.CLASSIC
      }
      val sourceLang = doc.optString("sourceLang", "en").trim().lowercase().takeIf { it.matches(Regex("[a-z]{2,5}")) } ?: "en"
      val targetLang = doc.optString("targetLang", "tr").trim().lowercase().takeIf { it.matches(Regex("[a-z]{2,5}")) } ?: "tr"
      return TranslationOptions(
        when (doc.optString("mode")) {
          "fullscreen" -> TranslationMode.FULLSCREEN
          "phone" -> TranslationMode.PHONE
          else -> TranslationMode.SUBTITLE
        },
        if (packageMode) EngineId.GOOGLE_CLOUD else EngineId.entries.find { it.key == doc.optString("engine") } ?: EngineId.OFFLINE,
        SubtitleRegion(area.x, area.y, area.w, area.h),
        (0 until minOf(exclusions?.length() ?: 0, 8)).mapNotNull { exclusions?.optJSONObject(it)?.rect() },
        doc.optLong("intervalMs", 300).coerceIn(50, 2000),
        doc.optLong("ttlMs", 2000).coerceIn(500, 10000),
        doc.optLong("minimumMs", 700).coerceIn(0, 3000),
        doc.optDouble("sensitivity", .5).takeIf(Double::isFinite)?.coerceIn(0.0, 1.0) ?: .5,
        doc.optInt("confirmations", 2).coerceIn(1, 4),
        (0 until minOf(glossary?.length() ?: 0, 80)).mapNotNull { index ->
          val term = glossary?.optJSONObject(index) ?: return@mapNotNull null
          val source = term.optString("source").trim().take(80)
          val target = term.optString("target").trim().take(120)
          if (source.isBlank() || target.isBlank()) null else GlossaryEntry(source, target)
        },
        ArchivePolicy(doc.optString("gameId", GENERAL_GAME).takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,80}")) } ?: GENERAL_GAME,
          doc.optBoolean("generalArchive", true), doc.optBoolean("shareEngines", false)),
        CloudLimits(doc.optInt("dailyCharacters", 10000).coerceIn(0, 10000000),
          doc.optInt("monthlyCharacters", 100000).coerceIn(0, 100000000)),
        system,
        sourceLang,
        targetLang,
        packageMode,
        packageMode && doc.optBoolean("packageGoogle", false),
      )
    }

    private fun JSONObject.rect(): FrameRect? {
      val x = optDouble("x")
      val y = optDouble("y")
      val w = optDouble("w")
      val h = optDouble("h")
      if (x !in 0.0..0.95 || y !in 0.0..0.95 || w < .05 || h < .05 ||
        !w.isFinite() || !h.isFinite() || x + w > 1.00001 || y + h > 1.00001) return null
      return FrameRect(x, y, minOf(w, 1 - x), minOf(h, 1 - y))
    }
  }
}
