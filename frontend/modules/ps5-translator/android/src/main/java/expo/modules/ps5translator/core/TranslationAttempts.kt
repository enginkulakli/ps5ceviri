package expo.modules.ps5translator.core

/** The pipeline owns the slots. The transport may register a release action on its I/O thread. */
internal class TranslationAttempt {
  var ticket = 0
  var onSend: (() -> Unit)? = null
  var onCancel: (() -> Unit)? = null
  @Volatile var sent = false
    private set
  var characters = 0
    private set
  fun sentBody(count: Int = 0) {
    if (!sent) {
      characters = count
      sent = true
      onSend?.invoke()
    }
  }
  @Volatile var cancelled = false
    private set
  @Volatile var transportAttached = false
    private set
  private var abort: (() -> Unit)? = null
  var canRelease = true

  fun attach(action: () -> Unit) {
    val alreadyCancelled = synchronized(this) {
      if (cancelled) true else { transportAttached = true; abort = action; false }
    }
    if (alreadyCancelled) action()
  }

  @Synchronized
  fun detach() { abort = null }

  fun cancel() {
    val action = synchronized(this) {
      cancelled = true
      abort.also { abort = null }
    }
    onCancel?.invoke()
    action?.invoke()
  }
}

internal class TranslationAttempts(private var maxConcurrent: Int = 2) {
  private val running = LinkedHashMap<String, TranslationAttempt>()
  val limit get() = maxConcurrent
  val room get() = (maxConcurrent - running.size).coerceAtLeast(0)
  val busy get() = running.isNotEmpty()

  fun setLimit(newLimit: Int) {
    maxConcurrent = newLimit.coerceIn(1, 6)
  }

  operator fun contains(key: String) = key in running

  fun releaseObsolete(visible: Set<String>, needed: Int) {
    val obsolete = running.entries.filter { (key, work) -> key !in visible && work.canRelease }
    for ((key, work) in obsolete.take((needed - room).coerceAtLeast(0))) {
      running.remove(key)
      work.cancel()
    }
  }

  fun start(key: String): TranslationAttempt = TranslationAttempt().also { running[key] = it }

  fun current(key: String, attempt: TranslationAttempt) = running[key] === attempt

  fun finish(key: String, attempt: TranslationAttempt) {
    if (current(key, attempt)) running.remove(key)
  }

  fun clear() {
    running.values.forEach(TranslationAttempt::cancel)
    running.clear()
  }
}
