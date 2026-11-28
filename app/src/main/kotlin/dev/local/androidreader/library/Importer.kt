package dev.local.androidreader.library

import dev.local.androidreader.diagnostics.DiagnosticLog
import dev.local.androidreader.source.ComicFormat
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Turns a downloaded or picked file into readable library files: PDFs, EPUBs, CBZs and CBRs are
 * moved in as they are, and archives that bundle several comics are unpacked.
 */
object Importer {
  private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "avif", "heic")

  fun isImage(name: String): Boolean {
    val base = name.substringAfterLast('/')
    return !base.startsWith(".") && "__MACOSX/" !in name && base.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS
  }

  private fun isComicFile(name: String): Boolean =
    !name.substringAfterLast('/').startsWith(".") &&
      "__MACOSX/" !in name &&
      ComicFormat.fromName(name).let { it != null && it != ComicFormat.ZIP }

  /** Identifies a file by its first bytes, so a wrong or missing extension does not matter. */
  fun sniff(file: File): ComicFormat? {
    val head = ByteArray(8)
    val read = file.inputStream().use { it.read(head) }
    if (read < 4) return null
    return when {
      head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() -> ComicFormat.ZIP
      String(head, 0, 4, Charsets.ISO_8859_1) == "Rar!" -> ComicFormat.CBR
      String(head, 0, 4, Charsets.ISO_8859_1) == "%PDF" -> ComicFormat.PDF
      else -> null
    }
  }

  /**
   * Ceilings on what unpacking an archive may write. A small archive can be built to expand into
   * an enormous amount of data; without a ceiling, importing one would fill the phone's storage.
   * The defaults are far above any real comic or book.
   */
  data class Limits(
    val maxEntryBytes: Long = 2L * 1024 * 1024 * 1024,
    val maxTotalBytes: Long = 8L * 1024 * 1024 * 1024,
    val maxEntries: Int = 50_000,
  )

  /** Counts down what one import may still write, across everything it unpacks. */
  private class Budget(val limits: Limits) {
    private var remaining = limits.maxTotalBytes

    fun checkEntries(count: Int) {
      if (count > limits.maxEntries) throw IOException("This archive has too many files to unpack safely ($count)")
    }

    /** An output stream that refuses to grow past the per-file and overall ceilings. */
    fun limit(out: OutputStream): OutputStream =
      object : OutputStream() {
        private var entry = 0L

        private fun spend(bytes: Int) {
          entry += bytes
          remaining -= bytes
          if (entry > limits.maxEntryBytes || remaining < 0) throw IOException("This archive is too large to unpack safely")
        }

        override fun write(b: Int) {
          spend(1)
          out.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
          spend(len)
          out.write(b, off, len)
        }

        override fun flush() = out.flush()

        override fun close() = out.close()
      }
  }

  /**
   * Imports [file] into [libraryDir] under [displayName] (extension is replaced as needed) and
   * deletes [file]. Returns the library files created.
   */
  fun import(file: File, libraryDir: File, displayName: String, limits: Limits = Limits()): List<File> =
    import(file, libraryDir, displayName, depth = 0, budget = Budget(limits))

  private fun import(file: File, libraryDir: File, displayName: String, depth: Int, budget: Budget): List<File> {
    libraryDir.mkdirs()
    val title = stripExtension(displayName)
    val nested = if (depth > 0) " (from inside a bundle)" else ""
    DiagnosticLog.log("import", "\"$displayName\"$nested arrived as ${DiagnosticLog.describe(file)}; ${DiagnosticLog.freeSpace(libraryDir)}")
    try {
      val added =
        when (sniff(file)) {
          ComicFormat.PDF -> listOf(moveInto(file, libraryDir, "$title.pdf"))
          ComicFormat.ZIP -> importZip(file, libraryDir, title, depth, budget)
          ComicFormat.CBR -> importRar(file, libraryDir, title, depth, budget)
          else -> throw IOException("\"$displayName\" is not a CBZ, CBR, ZIP, PDF or EPUB file")
        }
      DiagnosticLog.log("import", "\"$displayName\"$nested added to the library as:\n" + added.joinToString("\n") { DiagnosticLog.describe(it) })
      return added
    } catch (e: Throwable) {
      // Throwable, not Exception: running out of memory while unpacking is an Error, and it must
      // show up in the log like any other failure.
      DiagnosticLog.error("import", "\"$displayName\"$nested could not be imported", e)
      throw e
    } finally {
      file.delete()
    }
  }

  private fun importZip(file: File, libraryDir: File, title: String, depth: Int, budget: Budget): List<File> {
    var isEpub = false
    val extracted = ArrayList<Pair<File, String>>()
    val images =
      try {
        ZipFile(file).use { zip ->
          val names = zip.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList()
          budget.checkEntries(names.size)
          val bundledNames = names.filter(::isComicFile)
          DiagnosticLog.log("import", "\"$title\" is a ZIP with ${names.size} files: ${names.count(::isImage)} page images, ${bundledNames.size} comics inside")
          // An EPUB is itself a zip; this file is what marks one.
          if (names.any { it == "META-INF/container.xml" }) {
            isEpub = true
            0
          } else if (bundledNames.isNotEmpty() && depth == 0) {
            for (name in bundledNames) {
              val temp = File.createTempFile("bundle", ".tmp", libraryDir)
              extracted += temp to name.substringAfterLast('/')
              zip.getInputStream(zip.getEntry(name)).use { input -> budget.limit(temp.outputStream()).use { input.copyTo(it) } }
            }
            0
          } else {
            names.count(::isImage)
          }
        }
      } catch (e: Exception) {
        // Leave nothing half-unpacked behind.
        extracted.forEach { it.first.delete() }
        throw e
      }
    if (isEpub) return listOf(moveInto(file, libraryDir, "$title.epub"))
    if (extracted.isNotEmpty()) return importBundle(extracted, libraryDir, budget)
    if (images == 0) throw IOException("\"$title\" contains no comic pages")
    return listOf(moveInto(file, libraryDir, "$title.cbz"))
  }

  /**
   * A RAR of page images is kept exactly as it is and read in place, like any other reader does.
   * Only two kinds are unpacked: a RAR that bundles several comics, and a "solid" RAR, whose pages
   * cannot be reached out of order and which is therefore rewritten once as a CBZ.
   */
  private fun importRar(file: File, libraryDir: File, title: String, depth: Int, budget: Budget): List<File> {
    val bundled = ArrayList<Pair<File, String>>()
    var converted: File? = null
    try {
      RarFiles.open(file).use { rar ->
        if (rar.isPasswordProtected) throw IOException("\"$title\" is password protected")
        val entries = rar.entries
        budget.checkEntries(entries.size)
        val bundledEntries = entries.filter { isComicFile(it.name) }
        val pages = entries.filter { isImage(it.name) }
        val inAnyOrder = rar.readsInAnyOrder
        DiagnosticLog.log(
          "import",
          "\"$title\" is a RAR (version ${RarInfo.read(file)?.version ?: "unknown"}, read with ${rar.reader}) with ${entries.size} files: " +
            "${pages.size} page images, ${bundledEntries.size} comics inside, " +
            if (inAnyOrder) "pages readable in any order" else "solid, so pages only readable in sequence",
        )
        if (bundledEntries.isNotEmpty() && depth == 0) {
          for (entry in bundledEntries) {
            val temp = File.createTempFile("bundle", ".tmp", libraryDir)
            bundled.add(temp to entry.name.substringAfterLast('/'))
            budget.limit(temp.outputStream()).use { rar.copy(entry, it) }
          }
        } else if (pages.isEmpty()) {
          throw IOException("\"$title\" contains no comic pages")
        } else if (inAnyOrder) {
          // Unpack one page now, so a file the app cannot read is refused here with a reason
          // instead of failing later in the reader.
          rar.bytes(pages.minWithOrNull(compareBy(NaturalOrder) { it.name })!!)
        } else {
          converted =
            writeInto(libraryDir, "$title.cbz") { out ->
              ZipOutputStream(out.outputStream().buffered()).use { zip ->
                // Pages are already compressed images; storing them is faster and no larger.
                zip.setLevel(0)
                val used = HashSet<String>()
                // In archive order, which is the only order a solid archive can be read in.
                for (entry in pages) {
                  var name = entry.name.trimStart('/')
                  if (name.split('/').any { it == ".." }) name = name.substringAfterLast('/')
                  if (!used.add(name)) continue
                  zip.putNextEntry(ZipEntry(name))
                  // Each page counts against the ceilings; closing the limiter must not close the zip.
                  val page = budget.limit(object : FilterOutputStream(zip) { override fun close() = Unit })
                  rar.copy(entry, page)
                  page.flush()
                  zip.closeEntry()
                }
              }
            }
        }
      }
    } catch (e: Exception) {
      converted?.delete()
      bundled.forEach { it.first.delete() }
      if (e is IOException) throw e
      throw IOException("Could not read RAR archive \"$title\" (${e.javaClass.simpleName})", e)
    }
    converted?.let { return listOf(it) }
    if (bundled.isNotEmpty()) return importBundle(bundled, libraryDir, budget)
    return listOf(moveInto(file, libraryDir, "$title.cbr"))
  }

  private fun importBundle(parts: List<Pair<File, String>>, libraryDir: File, budget: Budget): List<File> {
    val results = ArrayList<File>()
    var firstError: IOException? = null
    for ((temp, name) in parts) {
      try {
        results += import(temp, libraryDir, name, depth = 1, budget = budget)
      } catch (e: IOException) {
        if (firstError == null) firstError = e
      } finally {
        temp.delete()
      }
    }
    if (results.isEmpty()) throw firstError ?: IOException("Archive contained no readable comics")
    return results
  }

  /**
   * Puts a complete file into the library. A rename is instant; where that is not possible (the
   * download folder and the library are on different storage) the file is copied, and the copy
   * gets its real name only once it is whole.
   */
  private fun moveInto(file: File, dir: File, name: String): File {
    synchronized(this) {
      val dest = uniqueFile(dir, name)
      if (file.renameTo(dest)) return dest
    }
    return writeInto(dir, name) { temp -> file.copyTo(temp, overwrite = true) }
  }

  /**
   * Creates a library file called [name] from whatever [write] puts in the file it is handed.
   *
   * The file is written under a temporary name, which the library does not show, and is renamed
   * only when it is complete and on disk. If the app is stopped part-way, or [write] fails, the
   * library is left without the file instead of with a damaged one.
   */
  internal fun writeInto(dir: File, name: String, write: (File) -> Unit): File {
    val temp = File.createTempFile(TEMP_PREFIX, TEMP_SUFFIX, dir)
    try {
      write(temp)
      // Make sure the contents have reached storage before the name says the file is finished.
      RandomAccessFile(temp, "rw").use { it.fd.sync() }
      // Two imports finishing together must not pick the same free name.
      synchronized(this) {
        val dest = uniqueFile(dir, name)
        if (!temp.renameTo(dest)) throw IOException("Could not save \"$name\" to the library")
        return dest
      }
    } finally {
      temp.delete()
    }
  }

  private const val TEMP_PREFIX = "importing"
  private const val TEMP_SUFFIX = ".tmp"

  /**
   * Deletes temporary files that an interrupted import or conversion left in [dir]. Only files
   * untouched for [olderThanMillis] go, so one that is being written right now is left alone.
   * Returns the names removed.
   */
  fun removeLeftovers(dir: File, olderThanMillis: Long = 24L * 60 * 60 * 1000, now: Long = System.currentTimeMillis()): List<String> {
    val removed =
      dir.listFiles { f -> f.isFile && f.name.endsWith(TEMP_SUFFIX) && now - f.lastModified() > olderThanMillis }
        .orEmpty()
        .filter { it.delete() }
        .map { it.name }
    if (removed.isNotEmpty()) DiagnosticLog.log("import", "Removed ${removed.size} leftover temporary files from interrupted imports")
    return removed
  }

  /** A safe library title: extension removed, characters that are illegal in file names dropped. */
  fun stripExtension(name: String): String {
    val base = if (ComicFormat.fromName(name) != null) name.substringBeforeLast('.') else name
    return base.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").replace(Regex("\\s+"), " ").trim().trim('.').ifEmpty { "comic" }
  }

  /** A file in [dir] called [name], or with " (2)", " (3)"… added if that is taken. */
  fun uniqueFile(dir: File, name: String): File {
    var candidate = File(dir, name)
    var n = 2
    while (candidate.exists()) {
      candidate = File(dir, "${name.substringBeforeLast('.')} ($n).${name.substringAfterLast('.')}")
      n++
    }
    return candidate
  }
}
