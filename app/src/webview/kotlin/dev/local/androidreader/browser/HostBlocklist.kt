package dev.local.androidreader.browser

import dev.local.androidreader.diagnostics.DiagnosticLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

/** Downloads [url] into [to], giving up if it turns out larger than [maxBytes]: a list is a few megabytes. */
internal fun OkHttpClient.downloadTo(url: String, to: File, maxBytes: Long) {
  newCall(Request.Builder().url(url).build()).execute().use { response ->
    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
    to.outputStream().use { out ->
      val buffer = ByteArray(64 * 1024)
      var total = 0L
      val input = response.body.byteStream()
      while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        total += n
        if (total > maxBytes) throw IOException("list is unreasonably large")
        out.write(buffer, 0, n)
      }
    }
  }
}

/**
 * A set of ad and tracker domains. A host is blocked when it or any parent domain is listed.
 *
 * Only a 64-bit fingerprint of each domain is kept, in one sorted array: several hundred thousand
 * domains then take a few megabytes instead of tens, and load from disk in an instant. Two
 * different domains sharing a fingerprint is possible in theory and would block one extra site;
 * with this many domains the chance for any given site is about one in fifty trillion.
 */
class HostBlocklist private constructor(private val fingerprints: LongArray) {
  val size: Int
    get() = fingerprints.size

  fun isBlocked(host: String): Boolean {
    val name = host.lowercase().trimEnd('.')
    var start = 0
    while (true) {
      // Never match on a bare top-level domain.
      if (name.indexOf('.', start) < 0) return false
      if (fingerprints.binarySearch(fingerprint(name, start)) >= 0) return true
      start = name.indexOf('.', start) + 1
    }
  }

  /** Saves the list in a compact form that [read] loads without parsing any text. */
  fun write(file: File) {
    DataOutputStream(file.outputStream().buffered()).use { out ->
      out.writeLong(MAGIC)
      out.writeInt(fingerprints.size)
      fingerprints.forEach(out::writeLong)
    }
  }

  companion object {
    private const val MAGIC = 0x4f52424c4f434b31L // "ORBLOCK1"
    private val VALID = Regex("^[a-z0-9_-]+(\\.[a-z0-9_-]+)+$")
    private val LOCAL = setOf("localhost.localdomain", "0.0.0.0", "127.0.0.1", "255.255.255.255")

    val EMPTY = HostBlocklist(LongArray(0))

    /** FNV-1a over the characters of [name] from [start] on. */
    private fun fingerprint(name: String, start: Int = 0): Long {
      var hash = -0x340d631b7bdddcdbL
      for (i in start until name.length) hash = (hash xor name[i].code.toLong()) * 0x100000001b3L
      return hash
    }

    private fun of(unsorted: LongArray): HostBlocklist {
      unsorted.sort()
      var kept = 0
      for (i in unsorted.indices) if (i == 0 || unsorted[i] != unsorted[i - 1]) unsorted[kept++] = unsorted[i]
      return HostBlocklist(unsorted.copyOf(kept))
    }

    /**
     * Reads the common list formats: hosts files (`0.0.0.0 ads.example`), plain domain lists,
     * and simple adblock rules (`||ads.example^`). Anything else is skipped.
     */
    fun parse(lines: Sequence<String>): HostBlocklist {
      var found = LongArray(1 shl 16)
      var count = 0
      for (raw in lines) {
        val line = raw.substringBefore('#').trim().lowercase()
        if (line.isEmpty() || line[0] == '!' || line[0] == '[') continue
        val candidates =
          if (line.startsWith("||")) listOf(line.removePrefix("||").substringBefore('^'))
          else line.split(' ', '\t').filter { it.isNotEmpty() }.let { if (it.size > 1) it.drop(1) else it }
        for (candidate in candidates) {
          if (candidate in LOCAL || !VALID.matches(candidate)) continue
          if (count == found.size) found = found.copyOf(count * 2)
          found[count++] = fingerprint(candidate)
        }
      }
      return of(found.copyOf(count))
    }

    fun merge(lists: Collection<HostBlocklist>): HostBlocklist {
      val all = LongArray(lists.sumOf { it.size })
      var at = 0
      for (list in lists) {
        list.fingerprints.copyInto(all, at)
        at += list.size
      }
      return of(all)
    }

    /** Loads a list saved by [write]; null if the file is missing or is not one. */
    fun read(file: File): HostBlocklist? =
      runCatching {
          DataInputStream(file.inputStream().buffered(1 shl 16)).use { input ->
            if (input.readLong() != MAGIC) return null
            val count = input.readInt()
            // The count comes from the file; it must agree with the file's real size.
            if (count < 0 || file.length() != 12L + 8L * count) return null
            val values = LongArray(count) { input.readLong() }
            of(values)
          }
        }
        .getOrNull()
  }
}

/**
 * Keeps the ad-domain lists on disk and refreshes each about once a week.
 *
 * Every source has its own saved copy, so one that cannot be fetched keeps its previous version
 * and does not hold back the others.
 */
class BlocklistStore(
  private val dir: File,
  private val client: OkHttpClient,
  private val sources: List<Source> = DEFAULT_SOURCES,
  private val minEntries: Int = MIN_ENTRIES,
) {
  data class Source(val id: String, val name: String, val url: String)

  /** Where one source stands: how many domains it gave, when, and what went wrong last time. */
  data class SourceStatus(val name: String, val domains: Int, val updatedAt: Long?, val lastError: String?)

  @Volatile private var list = HostBlocklist.EMPTY
  private val mutex = Mutex()
  private val loaded = HashMap<String, HostBlocklist>()
  private val errors = HashMap<String, String>()
  private val attemptedAt = HashMap<String, Long>()
  private var read = false

  val size: Int
    get() = list.size

  fun isBlocked(host: String): Boolean = list.isBlocked(host)

  private fun fileFor(source: Source) = File(dir, "blocklist-${source.id}.bin")

  fun status(): List<SourceStatus> =
    synchronized(loaded) {
      sources.map { source ->
        val file = fileFor(source)
        SourceStatus(source.name, loaded[source.id]?.size ?: 0, file.lastModified().takeIf { file.exists() }, errors[source.id])
      }
    }

  /** One line for the diagnostic log: the lists in use, their sizes and ages, and any failure. */
  fun describe(now: Long = System.currentTimeMillis()): String =
    "$size ad domains in use. " +
      status().joinToString("; ") { s ->
        val age = s.updatedAt?.let { "updated ${(now - it).coerceAtLeast(0) / 3_600_000} h ago" } ?: "never downloaded"
        "${s.name}: ${s.domains} domains, $age" + (s.lastError?.let { ", last update failed ($it)" } ?: "")
      }

  /** Reads the saved lists. Quick, and needs no network; safe to call repeatedly. */
  suspend fun load() =
    withContext(Dispatchers.IO) {
      mutex.withLock {
        if (read) return@withLock
        dir.mkdirs()
        for (source in sources) HostBlocklist.read(fileFor(source))?.let { synchronized(loaded) { loaded[source.id] = it } }
        rebuild()
        read = true
        // The single text list kept by earlier versions.
        File(dir.parentFile, "blocklist.txt").delete()
        DiagnosticLog.log("adblock", "Loaded from this device: ${describe()}")
      }
    }

  /** Downloads every source that is missing or stale. Returns true if anything changed. */
  suspend fun refresh(now: Long = System.currentTimeMillis()): Boolean =
    withContext(Dispatchers.IO) {
      mutex.withLock {
        var changed = false
        for (source in sources) {
          val file = fileFor(source)
          val fresh = file.exists() && now - file.lastModified() <= MAX_AGE_MS && source.id in loaded
          // After a failure, wait a while before asking the server again.
          val triedRecently = attemptedAt[source.id]?.let { now - it < RETRY_AFTER_MS } == true
          if (fresh || triedRecently) continue
          attemptedAt[source.id] = now
          try {
            val updated = download(source, now)
            synchronized(loaded) {
              loaded[source.id] = updated
              errors.remove(source.id)
            }
            changed = true
          } catch (e: Exception) {
            synchronized(loaded) { errors[source.id] = e.message ?: e.javaClass.simpleName }
          }
        }
        if (changed) rebuild()
        if (changed || errors.isNotEmpty()) DiagnosticLog.log("adblock", "After checking for updates: ${describe(now)}")
        changed
      }
    }

  /** Loads the saved lists, then updates any that are missing or stale. */
  suspend fun ensureLoaded(now: Long = System.currentTimeMillis()) {
    load()
    refresh(now)
  }

  private fun rebuild() {
    list = synchronized(loaded) { HostBlocklist.merge(loaded.values) }
  }

  private fun download(source: Source, now: Long): HostBlocklist {
    val text = File(dir, "blocklist-${source.id}.download")
    val compact = File(dir, "blocklist-${source.id}.tmp")
    try {
      client.downloadTo(source.url, text, MAX_DOWNLOAD_BYTES)
      val fresh = text.useLines(block = HostBlocklist::parse)
      // A tiny result means an error page or a moved list, not a real update; keep the old one.
      if (fresh.size < minEntries) throw IOException("list looked wrong (${fresh.size} entries)")
      // Written under another name first, so a half-written list can never be the one in use.
      fresh.write(compact)
      val file = fileFor(source)
      if (!compact.renameTo(file)) throw IOException("could not save the list")
      // The file's date is what says when the list was last updated.
      file.setLastModified(now)
      return fresh
    } finally {
      text.delete()
      compact.delete()
    }
  }

  companion object {
    /**
     * The lists used, all domain lists published on GitHub:
     * - Steven Black's unified hosts (MIT licence): a conservative base of ad and malware domains.
     * - HaGeZi Multi PRO (GPL 3): a much larger, actively maintained ad and tracker list.
     * - HaGeZi Pop-Up Ads (GPL 3): the networks behind pop-ups and forced redirects.
     * They are downloaded when the browser is used, never bundled with the app.
     */
    val DEFAULT_SOURCES =
      listOf(
        Source("stevenblack", "Steven Black hosts", "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts"),
        Source("hagezi-pro", "HaGeZi Multi PRO", "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/pro-onlydomains.txt"),
        Source("hagezi-popups", "HaGeZi Pop-Up Ads", "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/popupads-onlydomains.txt"),
      )
    const val MIN_ENTRIES = 1000
    private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    private const val RETRY_AFTER_MS = 6L * 60 * 60 * 1000
    private const val MAX_DOWNLOAD_BYTES = 64L * 1024 * 1024
  }
}
