package expo.modules.ps5translator

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import expo.modules.ps5translator.core.GtaMatch
import expo.modules.ps5translator.core.TranslationQuality
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong
import java.io.File
import java.io.SequenceInputStream
import java.util.Collections
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/** Read only from the archive worker. Never decompress on the OCR or UI thread. */
internal class GtaArchive private constructor(private val app: Context) {
  companion object {
    @Volatile var live = GtaSession()
      private set
    fun beginSession() = GtaSession().also { live = it }
    private var instance: GtaArchive? = null
    @Synchronized fun get(app: Context, worker: java.util.concurrent.Executor): GtaArchive =
      instance ?: GtaArchive(app).also {
        worker.execute(it::prepare)
        instance = it
      }
  }

  private val digest = "c22f277c431a18eb349c5c31583d4f2a1ab8ca9d21cc230f474ef83ed4f0bef2"
  private lateinit var store: GtaStore
  fun counts() = store.counts()
  fun find(raw: String) = store.find(raw)
  fun save(raw: String, tr: String, session: GtaSession) = store.save(raw, tr, session)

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
      store = GtaStore(file, File(app.noBackupFilesDir, "gta-learned-v1.sqlite"))
    }.onFailure { android.util.Log.w("GtaArchive", "GTA archive unavailable", it) }
  }

}

// One session per Remote Play pipeline. Late writes belong to their original session.
internal class GtaSession {
  private val hits = AtomicLong()
  private val online = AtomicLong()
  private val added = AtomicLong()
  private val failures = AtomicLong()
  fun hit() { hits.incrementAndGet() }
  fun translated() { online.incrementAndGet() }
  fun inserted() { added.incrementAndGet() }
  fun failed() { failures.incrementAndGet() }
  fun snapshot(): String = JSONObject().put("hits",hits.get()).put("online",online.get())
    .put("added",added.get()).put("failures",failures.get()).toString()
}

/** Confined to the serial archive executor. The learned database survives asset replacement. */
internal class GtaStore(base: File, extra: File) : java.io.Closeable {
  private val db = SQLiteDatabase.openDatabase(base.path, null,
    SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
  private val learned = SQLiteDatabase.openOrCreateDatabase(extra, null)
  private val insert: android.database.sqlite.SQLiteStatement
  private val initial: Long
  init {
    learned.execSQL("CREATE TABLE IF NOT EXISTS learned(en TEXT NOT NULL UNIQUE, tr TEXT NOT NULL)")
    insert = learned.compileStatement("INSERT OR IGNORE INTO learned(en,tr) VALUES(?,?)")
    initial = db.compileStatement("SELECT COUNT(*) FROM lines").use { it.simpleQueryForLong() }
  }
  fun counts(): String {
    val n = learned.compileStatement("SELECT COUNT(*) FROM learned").use { it.simpleQueryForLong() }
    return JSONObject().put("base",initial).put("added",n).put("total",initial+n).toString()
  }
  private fun exact(database: SQLiteDatabase, table: String, source: String): String? =
    database.rawQuery("SELECT tr FROM $table WHERE en=?", arrayOf(source)).use {
      if (it.moveToFirst()) it.getString(0) else null
    }

  fun find(raw: String): String? {
    val source = GtaMatch.clean(raw)
    if (source.isEmpty()) return null
    val base = exact(db,"lines",source)
    if (base != null && TranslationQuality.usable(source,base)) return base
    exact(learned,"learned",source)?.let { return it }
    if (source.length !in 15..800 || source.any(Char::isDigit)) return null
    val matches = mutableListOf<Pair<String,String>>()
    db.rawQuery("SELECT en,tr FROM lines WHERE visual=? LIMIT 9", arrayOf(GtaMatch.visual(source))).use {
      while (it.moveToNext()) matches.add(it.getString(0) to it.getString(1))
    }
    return GtaMatch.select(source, matches)
  }

  fun save(raw: String, tr: String, session: GtaSession) {
    val source = GtaMatch.clean(raw)
    if (source.isEmpty() || tr.isBlank() || find(source) != null) return
    insert.bindString(1,source)
    insert.bindString(2,tr)
    if (insert.executeInsert() != -1L) session.inserted()
  }

  override fun close() { insert.close(); learned.close(); db.close() }
}
