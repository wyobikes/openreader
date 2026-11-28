package dev.local.androidreader.diagnostics

import dev.local.androidreader.library.Importer
import dev.local.androidreader.library.NativeArchive
import dev.local.androidreader.library.RarFiles
import dev.local.androidreader.source.ComicFormat
import java.io.File
import java.util.zip.ZipFile

/** Tries every file in the library folder the way the reader would, and logs the ones that fail. */
object LibraryCheck {
  data class Report(val checked: Int, val problems: List<String>) {
    val summary: String
      get() =
        when {
          checked == 0 -> "The library folder is empty"
          problems.isEmpty() -> "Checked $checked files: all of them open"
          problems.all { it.startsWith("READERS DIFFER") } -> "Checked $checked files: all open, ${problems.size} read differently by the two RAR readers"
          else -> "Checked $checked files: ${problems.count { !it.startsWith("READERS DIFFER") }} with a problem"
        }
  }

  fun run(dir: File): Report {
    val files = dir.listFiles { f -> f.isFile }.orEmpty().sortedBy { it.name.lowercase() }
    val problems = files.mapNotNull { file -> problemWith(file)?.let { "$it\n${DiagnosticLog.describe(file)}" } }
    val report = Report(files.size, problems)
    DiagnosticLog.log("check", (listOf("${report.summary} (${DiagnosticLog.freeSpace(dir)})") + problems).joinToString("\n"))
    return report
  }

  /** What is wrong with [file], or null if it opens. */
  private fun problemWith(file: File): String? =
    try {
      when (file.extension.lowercase()) {
        // A comic is opened by what it contains, whichever of the two names it has.
        "cbz", "cbr" ->
          if (Importer.sniff(file) == ComicFormat.CBR) {
            RarFiles.open(file).use { rar ->
              val names = rar.entries.map { it.name }
              when {
                rar.isPasswordProtected -> "PROBLEM password protected"
                !rar.readsInAnyOrder -> "PROBLEM solid RAR, pages cannot be read out of order"
                names.none(Importer::isImage) -> "PROBLEM no page images among ${names.size} entries"
                else -> compareReaders(file)
              }
            }
          } else {
            ZipFile(file).use { zip ->
              val names = zip.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList()
              if (names.none(Importer::isImage)) "PROBLEM no page images among ${names.size} entries" else null
            }
          }
        "epub" -> ZipFile(file).use { zip -> if (zip.getEntry("META-INF/container.xml") == null) "PROBLEM not a complete EPUB" else null }
        "pdf" -> if (file.inputStream().use { it.readNBytesCompat(4) }.contentEquals("%PDF".toByteArray())) null else "PROBLEM does not start like a PDF"
        // Importing writes through temporary files; one left behind means an import was cut off.
        else -> "PROBLEM leftover file that is not part of the library"
      }
    } catch (e: Exception) {
      "PROBLEM cannot be opened: ${e.javaClass.name}: ${e.message}"
    }

  /**
   * The app is moving from junrar to libarchive for RAR files. This reads a comic with both and
   * reports any difference, so it is known which files, if any, depend on the one being dropped.
   * Null when both read every page and agree.
   */
  private fun compareReaders(file: File): String? {
    if (!NativeArchive.available) return null
    fun read(reader: RarFiles.Reader): Result<List<Pair<String, Long>>> = runCatching {
      RarFiles.open(file, reader).use { rar ->
        // Every page is unpacked in full, and summed up, so unreadable pages are found too.
        rar.entries.filter { Importer.isImage(it.name) }.map { entry ->
          val sum = java.util.zip.CRC32()
          rar.copy(
            entry,
            object : java.io.OutputStream() {
              override fun write(b: Int) = sum.update(b)

              override fun write(b: ByteArray, off: Int, len: Int) = sum.update(b, off, len)
            },
          )
          entry.name to sum.value
        }
      }
    }
    val libarchive = read(RarFiles.Reader.LIBARCHIVE)
    val junrar = read(RarFiles.Reader.JUNRAR)
    return when {
      libarchive.isFailure && junrar.isFailure -> "PROBLEM neither RAR reader can read every page (libarchive: ${libarchive.exceptionOrNull()?.message}; junrar: ${junrar.exceptionOrNull()?.message})"
      libarchive.isFailure -> "READERS DIFFER only junrar can read this (libarchive: ${libarchive.exceptionOrNull()?.message})"
      junrar.isFailure -> "READERS DIFFER only libarchive can read this (junrar: ${junrar.exceptionOrNull()?.message})"
      libarchive.getOrThrow().sortedBy { it.first } != junrar.getOrThrow().sortedBy { it.first } -> "READERS DIFFER the two RAR readers give different pages"
      else -> null
    }
  }

  private fun java.io.InputStream.readNBytesCompat(count: Int): ByteArray {
    val buffer = ByteArray(count)
    var read = 0
    while (read < count) {
      val n = read(buffer, read, count - read)
      if (n < 0) break
      read += n
    }
    return buffer.copyOf(read)
  }
}
