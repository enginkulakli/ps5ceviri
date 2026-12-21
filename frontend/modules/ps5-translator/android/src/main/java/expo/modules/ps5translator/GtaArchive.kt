package expo.modules.ps5translator

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import expo.modules.ps5translator.core.GtaMatch
import expo.modules.ps5translator.core.TranslationQuality
import java.io.File
import java.io.SequenceInputStream
import java.util.Collections
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/** Read only from the archive worker. Never decompress on the OCR or UI thread. */
internal class GtaArchive private constructor(private val app: Context) {
  companion object {
    private var instance: GtaArchive? = null
    @Synchronized fun get(app: Context, worker: java.util.concurrent.Executor): GtaArchive =
      instance ?: GtaArchive(app).also {
        worker.execute(it::prepare)
        instance = it
      }
  }

  private val digest = "c22f277c431a18eb349c5c31583d4f2a1ab8ca9d21cc230f474ef83ed4f0bef2"
  private var db: SQLiteDatabase? = null

  private fun prepare() {
    val file = File(app.noBackupFilesDir, "gta-$digest.sqlite")
    runCatching {
      if (!file.exists()) {
        val tmp = File(file.path + ".part")
        try {
          val hash = MessageDigest.getInstance("SHA-256")
          val parts = requireNotNull(app.assets.list("gta")).filter { it.endsWith(".bin") }.sorted()
          check(parts.size == 28)
          val streams = parts.map { app.assets.open("gta/$it") }
          GZIPInputStream(SequenceInputStream(Collections.enumeration(streams)), 65536).use { stream ->
            tmp.outputStream().use { out ->
              val buf = ByteArray(65536)
              while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                hash.update(buf, 0, n)
                out.write(buf, 0, n)
              }
              out.fd.sync()
            }
          }
          check(hash.digest().joinToString("") { "%02x".format(it) } == digest)
          check(tmp.renameTo(file))
        } finally { tmp.delete() }
      }
      db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
    }.onFailure { android.util.Log.w("GtaArchive", "GTA archive unavailable", it) }
  }

  fun find(raw: String): String? {
    val database = db ?: return null
    val source = GtaMatch.clean(raw)
    if (source.isEmpty() || source.length > 800) return null
    database.rawQuery("SELECT tr FROM lines WHERE en=?", arrayOf(source)).use {
      if (it.moveToFirst()) return it.getString(0).takeIf { tr -> TranslationQuality.usable(source,tr) }
    }
    if (source.length < 15 || source.any(Char::isDigit)) return null
    val matches = mutableListOf<Pair<String,String>>()
    database.rawQuery("SELECT en,tr FROM lines WHERE visual=? LIMIT 9", arrayOf(GtaMatch.visual(source))).use {
      while (it.moveToNext()) matches.add(it.getString(0) to it.getString(1))
    }
    return GtaMatch.select(source, matches)
  }
}
