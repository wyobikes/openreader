package dev.local.androidreader.browser

import dev.local.androidreader.diagnostics.DiagnosticLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File

/**
 * Keeps the filter lists for [AdEngine]: downloads them, builds the engine from them, and saves
 * the built engine so that the next start reads it back instead of parsing the lists again.
 *
 * Each list has its own saved copy; one that cannot be fetched keeps its previous version.
 */
class FilterListStore(
  private val dir: File,
  private val client: OkHttpClient,
  private val sources: List<Source> = DEFAULT_SOURCES,
  private val maxAgeMs: Long = MAX_AGE_MS,
) {
  data class Source(val id: String, val name: String, val url: String)

  /** The engine in use, or null while there is none (first run, or no native library). */
  @Volatile
  var engine: AdEngine? = null
    private set

  private val mutex = Mutex()
  private val errors = HashMap<String, String>()
  private val attemptedAt = HashMap<String, Long>()
  private var read = false

  private fun listFile(source: Source) = File(dir, "filters-${source.id}.txt")

  private val savedEngine = File(dir, "engine.bin")
  private val savedFrom = File(dir, "engine.from")

  /** Names exactly what a saved engine was built from; when this changes it has to be rebuilt. */
  private fun inputs(): String =
    ENGINE_FORMAT + sources.joinToString("") { source -> listFile(source).let { "|${source.id}:${it.length()}:${it.lastModified()}" } }

  fun describe(now: Long = System.currentTimeMillis()): String =
    if (!AdEngine.available) "The filter engine is not available on this device; only the domain lists are in use."
    else
      (if (engine == null) "No filter engine yet. " else "Filter engine ready. ") +
        sources.joinToString("; ") { source ->
          val file = listFile(source)
          val state = if (file.exists()) "${file.length() / 1024} KB, updated ${(now - file.lastModified()).coerceAtLeast(0) / 3_600_000} h ago" else "never downloaded"
          "${source.name}: $state" + (synchronized(errors) { errors[source.id] }?.let { ", last update failed ($it)" } ?: "")
        }

  /** Brings back the saved engine, or builds one from saved lists. Needs no network. */
  suspend fun load() =
    withContext(Dispatchers.IO) {
      mutex.withLock {
        if (read) return@withLock
        read = true
        dir.mkdirs()
        if (AdEngine.available) {
          val started = System.nanoTime()
          val fromDisk =
            if (savedEngine.exists() && runCatching { savedFrom.readText() }.getOrNull() == inputs()) {
              runCatching { AdEngine.load(savedEngine.readBytes()) }.getOrNull()
            } else null
          engine = fromDisk ?: build()
          val how = if (fromDisk != null) "read back" else "built from the lists"
          DiagnosticLog.log("adblock", "${describe()} (${if (engine == null) "nothing to load" else how} in ${(System.nanoTime() - started) / 1_000_000} ms)")
        } else {
          DiagnosticLog.log("adblock", describe())
        }
      }
    }

  /** Downloads every list that is missing or stale and rebuilds the engine if any changed. */
  suspend fun refresh(now: Long = System.currentTimeMillis()): Boolean =
    withContext(Dispatchers.IO) {
      mutex.withLock {
        if (!AdEngine.available) return@withLock false
        var changed = false
        for (source in sources) {
          val file = listFile(source)
          val fresh = file.exists() && now - file.lastModified() <= maxAgeMs
          val triedRecently = attemptedAt[source.id]?.let { now - it < RETRY_AFTER_MS } == true
          if (fresh || triedRecently) continue
          attemptedAt[source.id] = now
          val download = File(dir, "filters-${source.id}.download")
          try {
            client.downloadTo(source.url, download, MAX_DOWNLOAD_BYTES)
            // An error page or an empty file is not a list; keep what we have.
            val rules = download.useLines { lines -> lines.count { it.isNotBlank() && !it.startsWith("!") && !it.startsWith("<") } }
            if (rules < MIN_RULES) throw java.io.IOException("list looked wrong ($rules rules)")
            if (!download.renameTo(file)) throw java.io.IOException("could not save the list")
            file.setLastModified(now)
            synchronized(errors) { errors.remove(source.id) }
            changed = true
          } catch (e: Exception) {
            synchronized(errors) { errors[source.id] = e.message ?: e.javaClass.simpleName }
          } finally {
            download.delete()
          }
        }
        if (changed) {
          val started = System.nanoTime()
          build()?.let { built ->
            val old = engine
            engine = built
            // Waits for any request still being checked against the old engine, then frees it.
            old?.close()
          }
          DiagnosticLog.log("adblock", "${describe(now)} (rebuilt in ${(System.nanoTime() - started) / 1_000_000} ms)")
        } else if (synchronized(errors) { errors.isNotEmpty() }) {
          DiagnosticLog.log("adblock", describe(now))
        }
        changed
      }
    }

  private fun build(): AdEngine? {
    val lists = sources.map(::listFile).filter { it.exists() }
    if (lists.isEmpty()) return null
    val built = AdEngine.build(lists) ?: return null
    // Saved under another name first, so a half-written engine is never the one read back.
    runCatching {
      val bytes = built.serialize() ?: return@runCatching
      val temp = File(dir, "engine.tmp")
      temp.writeBytes(bytes)
      savedFrom.delete()
      if (temp.renameTo(savedEngine)) savedFrom.writeText(inputs()) else temp.delete()
    }
    return built
  }

  companion object {
    /**
     * The lists uBlock Origin enables by default, from the copy uBlock Origin publishes on
     * GitHub: EasyList and EasyPrivacy (GPL 3 / CC BY-SA) and uBlock's own filters (GPL 3).
     * Downloaded when the browser is used, never bundled with the app.
     */
    private const val CDN = "https://raw.githubusercontent.com/uBlockOrigin/uAssetsCDN/main"
    val DEFAULT_SOURCES =
      listOf(
        Source("easylist", "EasyList", "$CDN/thirdparties/easylist.txt"),
        Source("easyprivacy", "EasyPrivacy", "$CDN/thirdparties/easyprivacy.txt"),
        Source("ublock-filters", "uBlock filters", "$CDN/filters/filters.min.txt"),
        Source("ublock-badware", "uBlock filters, badware", "$CDN/filters/badware.min.txt"),
        Source("ublock-privacy", "uBlock filters, privacy", "$CDN/filters/privacy.min.txt"),
        Source("ublock-quick-fixes", "uBlock filters, quick fixes", "$CDN/filters/quick-fixes.min.txt"),
        Source("ublock-unbreak", "uBlock filters, unbreak", "$CDN/filters/unbreak.min.txt"),
      )

    /** Changes whenever a saved engine from before can no longer be read back. */
    private const val ENGINE_FORMAT = "adblock-0.13.6/1"
    const val MIN_RULES = 50
    private const val MAX_AGE_MS = 3L * 24 * 60 * 60 * 1000
    private const val RETRY_AFTER_MS = 6L * 60 * 60 * 1000
    private const val MAX_DOWNLOAD_BYTES = 64L * 1024 * 1024
  }
}
