package expo.modules.ps5translator

import android.content.Context
import expo.modules.ps5translator.core.cleanOcr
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
    fun beginSession() = GtaSession().also { it.configure(live.tracing); live = it }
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
  fun requirePackage() = check(store.hasPackage) { "Hazır paket açılamadı" }
  fun lookup(raw: String) = store.lookup(raw)
  fun save(raw: String, tr: String, session: GtaSession, ticket: Int) = store.save(raw, tr, session, ticket)

  private fun installIndex() {
    val hashes = app.assets.open("gta28.sha").bufferedReader().use { it.readText().trim().lines() }
    val dir = app.noBackupFilesDir
    for ((n,name) in listOf("gta28.sqlite","gta28.bits").withIndex()) {
      val out = File(dir,name)
      val marker = File(dir,"$name.sha")
      if (out.exists() && marker.exists() && marker.readText() == hashes[n] &&
        (n != 1 || out.length() == 524288L)) continue
      val tmp = File(dir,"$name.part")
      val stream = if (n == 0) GZIPInputStream(app.assets.open("gta28.bin"),65536)
                   else app.assets.open("gta28.bits")
      val hash = MessageDigest.getInstance("SHA-256")
      java.security.DigestInputStream(stream,hash).use { input ->
        tmp.outputStream().use { input.copyTo(it,65536) }
      }
      check(hash.digest().joinToString("") { "%02x".format(it) } == hashes[n])
      check(tmp.renameTo(out))
      marker.writeText(hashes[n])
    }
  }

  private fun prepare() {
    val file = File(app.noBackupFilesDir, "gta-$digest.sqlite")
    runCatching {
      if (!file.exists() || file.length() != 62078976L) {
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
      val indexed = runCatching { installIndex() }.isSuccess
      val extra = File(app.noBackupFilesDir, "gta-learned-v1.sqlite")
      store = runCatching { GtaStore(file, extra, indexed) }.getOrElse { GtaStore(file, extra, false) }
      if (!indexed) live.event("INDEX_UNAVAILABLE")
    }.onFailure { android.util.Log.w("GtaArchive", "GTA archive unavailable", it) }
  }

}

// One session per Remote Play pipeline. Late writes belong to their original session.
internal class GtaSession {
  private val hits = AtomicLong()
  private val learned = AtomicLong()
  private val ram = AtomicLong()
  private val http = AtomicLong()
  private val retries = AtomicLong()
  private val online = AtomicLong()
  private val added = AtomicLong()
  private val failures = AtomicLong()
  private val rejected = AtomicLong()
  private val plates = AtomicLong()
  private val trace = ArrayDeque<String>()
  private val start = System.nanoTime()
  private val openings = AtomicLong()
  @Volatile var tracing = true
    private set
  // Keep only numeric events in RAM. Starting an export or resuming the
  // recorder must not erase the activity that led the user to open it.
  init { event("SESSION_START") }
  @Synchronized fun configure(on: Boolean) {
    if (tracing == on) return
    if (!on) event("TRACE_PAUSE")
    tracing = on
    if (on) event("TRACE_RESUME")
  }
  // Closed vocabulary at call sites. No OCR, translations, endpoints or exception messages.
  @Synchronized fun record(code: String, a: Int, b: Int, c: Int, d: Int) {
    if (!tracing) return
    if (trace.size >= 1600) trace.removeFirst()
    if (code=="PHONE_IN" || code=="SCREEN_CHAT_START") openings.incrementAndGet()
    trace.addLast("${(System.nanoTime()-start)/1000000},${openings.get()},$code,$a,$b,$c,$d")
  }
  fun event(code: String, a: Int=0, b: Int=0, c: Int=0, d: Int=0) {
    if (tracing) record(code,a,b,c,d)
  }
  fun diagnostic(): String {
    val copy = synchronized(this) { trace.toList() }
    return "PS5 4.3.0 (35) "+snapshot()+"\nms,opening,event,a,b,c,d\n"+copy.joinToString("\n")
  }
  fun hit() { hits.incrementAndGet() }
  fun learnedHit() { learned.incrementAndGet() }
  fun ramHit() { ram.incrementAndGet(); event("RAM") }
  fun request(retry: Boolean, ticket: Int) {
    http.incrementAndGet()
    if (retry) retries.incrementAndGet()
    event(if (retry) "HTTP_RETRY" else "HTTP_SEND",ticket)
  }
  fun plate() { plates.incrementAndGet(); event("PLATE_REJECT") }
  fun translated(id: Int) { online.incrementAndGet(); event("ONLINE_OK",id) }
  fun translated() = translated(0)
  fun inserted(ticket: Int) { added.incrementAndGet(); event("INSERT",ticket) }
  fun failed() { failures.incrementAndGet(); event("STORE_ERROR") }
  fun invalid() { rejected.incrementAndGet(); event("SKIP_UNCERTAIN") }
  fun snapshot(): String = JSONObject().put("hits",hits.get()+learned.get()).put("online",online.get())
    .put("baseHits",hits.get()).put("learnedHits",learned.get()).put("ram",ram.get())
    .put("http",http.get()).put("retries",retries.get()).put("plates",plates.get())
    .put("events",synchronized(this) { trace.size }).put("rejected",rejected.get()).put("tracing",if (tracing) 1L else 0L)
    .put("added",added.get()).put("failures",failures.get()).toString()
}

internal data class GtaResult(val text: String?, val kind: String)

/** Confined to the serial archive executor. The learned database survives asset replacement. */
internal class GtaStore @JvmOverloads constructor(base: File, extra: File, indexed: Boolean = true) : java.io.Closeable {
  private val side = File(base.parentFile, "gta28.sqlite").takeIf { indexed && it.exists() }?.let {
    SQLiteDatabase.openDatabase(it.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
  }
  private val filter = File(base.parentFile,"gta28.bits").takeIf { side != null && it.length()==524288L }?.readBytes()
  private fun possible(key: String, block: Int): Boolean {
    val bits = filter ?: return true
    if (key.any { it.code > 127 }) return true
    val h = key.hashCode() and 0xfffff
    return (bits[block*131072+(h ushr 3)].toInt() and (1 shl (h and 7))) != 0
  }
  private val db = SQLiteDatabase.openDatabase(base.path, null,
    SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
  private val learned = SQLiteDatabase.openOrCreateDatabase(extra, null)
  private val insert: android.database.sqlite.SQLiteStatement
  private val initial: Long
  private val learnedKeys = HashMap<String,String>()
  val hasPackage: Boolean
  private fun remember(en: String, tr: String) {
    val key = GtaMatch.packageKey(cleanOcr(en))
    val existing = learnedKeys[key]
    learnedKeys[key] = if (existing == null || existing == tr) tr else ""
  }
  init {
    learned.execSQL("CREATE TABLE IF NOT EXISTS learned(en TEXT NOT NULL UNIQUE, tr TEXT NOT NULL)")
    learned.rawQuery("SELECT en,tr FROM learned", emptyArray()).use {
      while (it.moveToNext()) remember(it.getString(0),it.getString(1))
    }
    insert = learned.compileStatement("INSERT OR IGNORE INTO learned(en,tr) VALUES(?,?)")
    val size = side?.compileStatement("SELECT COUNT(*) FROM pack")?.use { it.simpleQueryForLong() }
    hasPackage = size == 458915L
    initial = if (hasPackage) requireNotNull(size) else db.compileStatement("SELECT COUNT(*) FROM lines").use { it.simpleQueryForLong() }
  }
  fun counts(): String {
    val n = learned.compileStatement("SELECT COUNT(*) FROM learned").use { it.simpleQueryForLong() }
    return JSONObject().put("base",initial).put("added",n).put("total",initial+n).toString()
  }
  private fun exact(database: SQLiteDatabase, table: String, source: String): String? =
    database.rawQuery("SELECT tr FROM $table WHERE en=?", arrayOf(source)).use {
      if (it.moveToFirst()) it.getString(0) else null
    }

  fun find(raw: String): String? = lookup(raw).text

  private fun alias(raw: String, name: String? = null): GtaResult? {
    if (raw.isBlank()) return null
    val index = side ?: return null
    val key = GtaMatch.aliasKey(raw)
    if (!possible(key,1)) return null
    index.rawQuery("SELECT tr,kind,names FROM aliases WHERE en=?", arrayOf(key)).use {
      if (!it.moveToFirst()) return null
      if (it.getString(1)=="conflict") return GtaResult(null,"conflict")
      if (name != null && name.lowercase() !in it.getString(2).split('|')) return null
      if (it.getString(1)=="missing_question" && !raw.last().isLetter()) return null
      val tr = it.getString(0)
      if (!TranslationQuality.usable(raw,tr)) return null
      return if (name == null) GtaResult(tr,it.getString(1))
        else GtaResult("$name: $tr","speaker")
    }
  }

  // Primary key (k,en). Prefer exact spelling, reject conflicting punctuation variants.
  private fun packed(key: String, source: String, clean: String, allowVariant: Boolean): GtaResult? {
    if (!hasPackage || key.isEmpty() || !possible(key,3)) return null
    var variant: String? = null
    var nearest: String? = null
    var distance = Int.MAX_VALUE
    var conflict = false
    checkNotNull(side).rawQuery("SELECT en,tr FROM pack WHERE k=?", arrayOf(key)).use {
      while (it.moveToNext()) {
        val en = it.getString(0)
        val tr = it.getString(1)
        if (!TranslationQuality.usable(en,tr)) continue
        if (en == source || en == clean) return GtaResult(tr,"package")
        val delta = GtaMatch.punctuationDistance(en,clean)
        if (delta < distance) {
          distance = delta
          nearest = tr
        }
        if (variant != null && variant != tr) conflict = true
        variant = tr
      }
    }
    // A position-preserving swap can disambiguate "Wait." from "Wait..." even
    // if a bare "Wait" would also be a possible lost question mark.
    if (nearest != null && (allowVariant || distance > 0)) return GtaResult(nearest,"punctuation")
    if (!allowVariant) return null
    if (conflict) return GtaResult(null,"conflict")
    return variant?.takeIf { TranslationQuality.usable(clean,it) }?.let { GtaResult(it,"punctuation") }
  }

  fun lookup(raw: String): GtaResult {
    val source = GtaMatch.clean(raw)
    if (source.isEmpty()) return GtaResult(null,"empty")
    val base = if (possible(source,0)) exact(db,"lines",source) else null
    if (base != null && TranslationQuality.usable(source,base)) return GtaResult(base,"exact")
    val clean = if (raw == source && source.none { it.code > 127 } &&
      !source.contains(" .") && !source.contains(" ,") && !source.contains(" ?") &&
      !source.contains(" !") && !source.contains(" :") && !source.contains(" ;") &&
      !source.contains(" %")) source else cleanOcr(raw)
    val key = GtaMatch.packageKey(clean)
    val alias = alias(clean)
    val match = packed(key,source,clean,alias?.kind != "conflict")
    if (match?.text != null) return match
    learnedKeys[key]?.let { stored ->
      // A collision in older personal data may only resolve by exact spelling.
      val tr = stored.takeIf { it.isNotEmpty() } ?: exact(learned,"learned",source)
        ?: if (clean != source) exact(learned,"learned",clean) else null
      if (tr != null && TranslationQuality.usable(clean,tr)) return GtaResult(tr,"learned")
    }
    if (match != null) return match
    if (alias != null) return alias
    val colon=clean.indexOf(": ")
    if (colon in 2..31) {
      val body=clean.substring(colon+2)
      if (body.length >= 5 && ':' !in body) alias(body,clean.substring(0,colon))?.let { return it }
      return GtaResult(null,"speaker_miss")
    }
    if (base != null) return GtaResult(null,"quality")
    if (source.length !in 15..800 || source.any(Char::isDigit)) return GtaResult(null,"strict")
    val visual = GtaMatch.visual(source)
    if (!possible(visual,2)) return GtaResult(null,"absent")
    val matches = mutableListOf<Pair<String,String>>()
    db.rawQuery("SELECT en,tr FROM lines WHERE visual=? LIMIT 9", arrayOf(visual)).use {
      while (it.moveToNext()) matches.add(it.getString(0) to it.getString(1))
    }
    val hit = GtaMatch.select(source, matches)
    return GtaResult(hit,when { hit != null -> "visual"; matches.isEmpty() -> "absent"
      matches.size > 1 -> "ambiguous"; else -> "unsafe" })
  }

  @JvmOverloads fun save(raw: String, tr: String, session: GtaSession, ticket: Int = 0) {
    val source = cleanOcr(raw)
    if (!GtaMatch.learnable(source,tr)) { session.invalid(); return }
    val prior = lookup(source)
    if (prior.text != null) { session.event("ALREADY_KNOWN",ticket); return }
    if (prior.kind == "conflict") { session.invalid(); return }
    insert.bindString(1,source)
    insert.bindString(2,tr)
    if (insert.executeInsert() != -1L) { remember(source,tr); session.inserted(ticket) }
  }

  override fun close() { insert.close(); side?.close(); learned.close(); db.close() }
}
