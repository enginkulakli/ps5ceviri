package expo.modules.ps5translator

import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/** Bounded display history. Clearing it must never delete archive translations or settings. */
internal object RecentTranslations {
  private val io = Executors.newSingleThreadExecutor()
  val revision = AtomicLong()

  private fun file(dir: File) = AtomicFile(File(dir, "recent-translations.json"))

  private fun rows(dir: File): JSONArray = try {
    JSONArray(String(file(dir).readFully(), Charsets.UTF_8))
  } catch (_: FileNotFoundException) {
    JSONArray()
  }

  fun read(dir: File): String = io.submit<String> { rows(dir).toString() }.get()

  fun clear(dir: File): Int = io.submit<Int> {
    val count = runCatching { rows(dir).length() }.getOrDefault(0)
    file(dir).delete()
    check(!file(dir).baseFile.exists()) { "Geçmiş silinemedi." }
    revision.incrementAndGet()
    count
  }.get()

  fun record(dir: File, pairs: List<Pair<String, String>>, sourceLang: String = "en", targetLang: String = "tr") {
    if (pairs.isEmpty()) return
    val time = System.currentTimeMillis()
    io.execute {
      try {
        val recent = JSONArray()
        val seen = hashSetOf<List<String>>()
        fun add(row: JSONObject) {
          val key = listOf("source_lang","target_lang","source_text","translated_text").map { row.getString(it) }
          if (recent.length() < 50 && seen.add(key)) recent.put(row)
        }
        for ((source, result) in pairs) {
          if (source.isBlank() || result.isBlank()) continue
          add(JSONObject().put("id", UUID.randomUUID().toString()).put("created_at", time)
            .put("source_lang", sourceLang).put("target_lang", targetLang)
            .put("source_text", source).put("translated_text", result))
        }
        if (recent.length() == 0) return@execute
        val old = rows(dir)
        for (i in 0 until old.length()) add(old.getJSONObject(i))
        val dest = file(dir)
        val stream = dest.startWrite()
        try {
          stream.write(recent.toString().toByteArray(Charsets.UTF_8))
          dest.finishWrite(stream)
        } catch (error: Exception) {
          dest.failWrite(stream)
          throw error
        }
        revision.incrementAndGet()
      } catch (error: Exception) {
        // History is optional. Never log message contents or interrupt Remote Play.
        android.util.Log.w("PS5History", "Geçmiş yazılamadı: " + error.javaClass.simpleName)
      }
    }
  }
}
