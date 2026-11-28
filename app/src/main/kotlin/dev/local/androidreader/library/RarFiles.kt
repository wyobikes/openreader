package dev.local.androidreader.library

import com.github.junrar.Archive
import com.github.junrar.ArchiveOptions
import com.github.junrar.exception.BadRarArchiveException
import com.github.junrar.exception.CorruptHeaderException
import com.github.junrar.exception.CrcErrorException
import com.github.junrar.exception.NotRarArchiveException
import com.github.junrar.exception.RarException
import com.github.junrar.exception.UnsupportedDictionarySizeException
import com.github.junrar.exception.UnsupportedRarEncryptedException
import com.github.junrar.exception.UnsupportedRarMethodException
import com.github.junrar.exception.UnsupportedRarVersionException
import com.github.junrar.exception.WrongPasswordException
import com.github.junrar.rarfile.FileHeader
import dev.local.androidreader.diagnostics.DiagnosticLog
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile

/** One file inside a RAR archive. [index] is its place in the archive, counting folders too. */
data class RarEntry(val index: Int, val name: String, val size: Long, val isEncrypted: Boolean = false)

/** An open RAR archive (a CBR comic), whichever library is reading it. */
interface RarArchive : Closeable {
  /** The library doing the reading, for the diagnostic log. */
  val reader: String

  /** The files in the archive, in archive order, with folders left out and names using forward slashes. */
  val entries: List<RarEntry>

  val isPasswordProtected: Boolean

  /**
   * Whether any one file can be unpacked on its own. In a "solid" archive each file depends on
   * the ones before it, so reaching page 50 would mean unpacking pages 1 to 49 first.
   */
  val readsInAnyOrder: Boolean

  /** Unpacks one file to [out], refusing to write more than [limit] bytes. */
  fun copy(entry: RarEntry, out: OutputStream, limit: Long = Long.MAX_VALUE)

  /** Unpacks one file into memory, refusing anything larger than [limit] bytes. */
  fun bytes(entry: RarEntry, limit: Long = RarFiles.MAX_PAGE_BYTES): ByteArray {
    if (entry.size > limit) throw IOException("This page is too large to open")
    val out = ByteArrayOutputStream(entry.size.coerceIn(0, 16L * 1024 * 1024).toInt())
    copy(entry, out, limit)
    return out.toByteArray()
  }
}

/**
 * What a RAR file says about itself in its first few bytes, read without either library: which
 * generation of the format it is, whether it is solid, and whether even its list of files is
 * locked behind a password.
 */
data class RarInfo(val version: Int, val isSolid: Boolean, val headersEncrypted: Boolean) {
  companion object {
    private val RAR4 = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x00)
    private val RAR5 = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x01, 0x00)

    /** Null when the file does not start like a RAR archive. */
    fun read(file: File): RarInfo? =
      runCatching {
          val head = ByteArray(64)
          val length = RandomAccessFile(file, "r").use { it.read(head) }
          fun startsWith(magic: ByteArray) = length >= magic.size && magic.indices.all { head[it] == magic[it] }
          when {
            startsWith(RAR5) -> {
              var at = RAR5.size + 4 // the checksum of the first header
              // Numbers are stored seven bits at a time, lowest first, with the top bit meaning "more follows".
              fun number(): Long {
                var value = 0L
                var shift = 0
                while (at < length) {
                  val byte = head[at++].toInt() and 0xff
                  value = value or ((byte and 0x7f).toLong() shl shift)
                  if (byte and 0x80 == 0) return value
                  shift += 7
                }
                return value
              }
              number() // header size
              val type = number()
              val flags = number()
              if (flags and 1L != 0L) number() // extra area size
              when (type) {
                1L -> RarInfo(5, isSolid = number() and 4L != 0L, headersEncrypted = false)
                // An "encryption header" comes first when the whole archive is locked.
                4L -> RarInfo(5, isSolid = false, headersEncrypted = true)
                else -> RarInfo(5, isSolid = false, headersEncrypted = false)
              }
            }
            startsWith(RAR4) && length >= RAR4.size + 5 && head[RAR4.size + 2] == 0x73.toByte() -> {
              val flags = (head[RAR4.size + 3].toInt() and 0xff) or ((head[RAR4.size + 4].toInt() and 0xff) shl 8)
              RarInfo(4, isSolid = flags and 0x0008 != 0, headersEncrypted = flags and 0x0080 != 0)
            }
            startsWith(RAR4) -> RarInfo(4, isSolid = false, headersEncrypted = false)
            else -> null
          }
        }
        .getOrNull()
  }
}

/** How the app opens RAR archives; shared by importing, the reader and the library check. */
object RarFiles {
  /** The largest single page the reader will unpack into memory. */
  const val MAX_PAGE_BYTES = 256L * 1024 * 1024

  /**
   * The most working memory junrar may be asked for. An archive states its own figure, and the
   * format allows gigabytes; honouring that would let one file exhaust the app's memory.
   * (libarchive has the same 64 MB ceiling built in.)
   */
  const val MAX_DICTIONARY_BYTES = 64L * 1024 * 1024

  enum class Reader {
    LIBARCHIVE,
    JUNRAR,
  }

  /** Unpacking is memory-hungry, so only one archive is unpacked at a time across the app. */
  private val unpacking = Any()

  /**
   * Opens [file] with libarchive, which is what the app is moving to. Where libarchive cannot
   * read an archive, junrar still does for now, and the diagnostic log says so, so that it is
   * known which files depend on it.
   */
  fun open(file: File): RarArchive = if (NativeArchive.available) Preferring(file) else Junrar(file)

  /** Opens [file] with one particular library, with no fallback: for comparing the two. */
  fun open(file: File, reader: Reader): RarArchive =
    when (reader) {
      Reader.LIBARCHIVE -> Libarchive(file)
      Reader.JUNRAR -> Junrar(file)
    }

  private class CountingStream(private val out: OutputStream, private val limit: Long) : OutputStream() {
    private var written = 0L

    private fun spend(bytes: Int) {
      written += bytes
      if (written > limit) throw IOException("This page is too large to open")
    }

    override fun write(b: Int) {
      spend(1)
      out.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
      spend(len)
      out.write(b, off, len)
    }
  }

  /** libarchive: walks the archive from the front, keeping its place between requests. */
  private class Libarchive(private val file: File) : RarArchive {
    override val reader = "libarchive"
    private val info = RarInfo.read(file)
    override val entries: List<RarEntry>
    override val isPasswordProtected: Boolean
    override val readsInAnyOrder: Boolean = info?.isSolid != true

    /** An open pass over the archive, and the index of the entry it has reached (-1 before the first). */
    private var pass: NativeArchive? = null
    private var reached = -1

    init {
      if (info?.headersEncrypted == true) {
        entries = emptyList()
        isPasswordProtected = true
      } else {
        val found = ArrayList<RarEntry>()
        var encrypted = false
        translating {
          NativeArchive.open(file).use { archive ->
            var index = 0
            while (true) {
              val entry = archive.next() ?: break
              if (!entry.isDirectory) found += RarEntry(index, entry.name, entry.size, entry.isEncrypted)
              index++
            }
            encrypted = archive.hasEncryptedEntries()
          }
        }
        entries = found
        isPasswordProtected = encrypted || found.any { it.isEncrypted }
      }
    }

    @Synchronized
    override fun copy(entry: RarEntry, out: OutputStream, limit: Long) =
      synchronized(unpacking) {
        translating {
          // Going back, or asking again for an entry already read, means starting a new pass.
          if (pass == null || reached >= entry.index) {
            pass?.close()
            pass = NativeArchive.open(file)
            reached = -1
          }
          val archive = pass!!
          try {
            while (reached < entry.index) {
              archive.next() ?: throw IOException("This archive is damaged")
              reached++
            }
            archive.copyTo(out, limit)
            Unit
          } catch (e: IOException) {
            // A pass that failed part-way cannot be trusted to continue.
            pass?.close()
            pass = null
            throw e
          }
        }
      }

    @Synchronized
    override fun close() {
      pass?.close()
      pass = null
    }

    private inline fun <T> translating(block: () -> T): T =
      try {
        block()
      } catch (e: IOException) {
        throw IOException(describe(e.message.orEmpty()), e)
      }

    /** libarchive's messages are written for programmers; these are for readers. */
    private fun describe(message: String): String {
      val text = message.lowercase()
      return when {
        "too large to open" in text -> message
        "encrypt" in text -> "This archive is password protected"
        "solid archive support unavailable" in text -> "This is an old-style solid RAR, which libarchive cannot read"
        "dictionary size" in text || "allocate" in text || "memory" in text -> "This archive needs more memory to unpack than the app allows"
        "unsupported" in text || "not supported" in text || "no support" in text -> "This archive uses a kind of RAR compression the app cannot read"
        "not a rar archive" in text -> message
        else -> "This archive is damaged" + if (message.isBlank()) "" else " ($message)"
      }
    }
  }

  /** junrar: can fetch any file directly, and reads the oldest RAR variants. */
  private class Junrar(file: File) : RarArchive {
    override val reader = "junrar"
    private val archive = translating { Archive(file, ArchiveOptions.builder().maxDictionarySize(MAX_DICTIONARY_BYTES).build()) }
    private val headers: List<FileHeader>
    override val entries: List<RarEntry>
    override val isPasswordProtected: Boolean
    override val readsInAnyOrder: Boolean

    init {
      try {
        headers = translating { archive.fileHeaders }
        entries =
          headers.mapIndexedNotNull { index, header ->
            if (header.isDirectory) null else RarEntry(index, header.fileName.replace('\\', '/'), header.fullUnpackSize, header.isEncrypted)
          }
        isPasswordProtected = translating { archive.isEncrypted } || entries.any { it.isEncrypted }
        readsInAnyOrder = archive.mainHeader?.isSolid != true && headers.none { it.isSolid }
      } catch (e: Throwable) {
        archive.close()
        throw e
      }
    }

    override fun copy(entry: RarEntry, out: OutputStream, limit: Long) =
      synchronized(unpacking) { translating { archive.extractFile(headers[entry.index], CountingStream(out, limit)) } }

    override fun close() = archive.close()

    private inline fun <T> translating(block: () -> T): T =
      try {
        block()
      } catch (e: RarException) {
        // A limit hit while unpacking arrives wrapped in junrar's own exception.
        (e.cause as? IOException)?.takeIf { "too large" in it.message.orEmpty() }?.let { throw it }
        throw IOException(describe(e), e)
      }

    private fun describe(e: RarException): String =
      when (e) {
        is UnsupportedDictionarySizeException -> "This archive needs more memory to unpack than the app allows"
        is UnsupportedRarEncryptedException, is WrongPasswordException -> "This archive is password protected"
        is UnsupportedRarVersionException, is UnsupportedRarMethodException -> "This archive uses a kind of RAR compression the app cannot read"
        is CrcErrorException, is CorruptHeaderException, is BadRarArchiveException, is NotRarArchiveException -> "This archive is damaged"
        // junrar's plain error is what it gives for data that ends early or does not unpack.
        else -> "This archive is damaged"
      }
  }

  /**
   * libarchive first; junrar for whatever libarchive cannot manage. Each time junrar has to step
   * in, the diagnostic log gets a line naming the file and the reason.
   */
  private class Preferring(private val file: File) : RarArchive {
    private var current: RarArchive =
      try {
        Libarchive(file)
      } catch (e: IOException) {
        fallBack(e)
      }

    override val reader: String
      get() = current.reader

    override val entries: List<RarEntry>
      get() = current.entries

    override val isPasswordProtected: Boolean
      get() = current.isPasswordProtected

    override val readsInAnyOrder: Boolean
      get() = current.readsInAnyOrder

    /** Set once junrar has taken over part-way: the caller's entries are then matched to junrar's by name. */
    private var byName: Map<String, RarEntry>? = null

    private fun fallBack(reason: IOException): RarArchive {
      val other =
        try {
          Junrar(file)
        } catch (second: IOException) {
          // Neither can read it: report what the library the app is moving to said.
          throw reason
        }
      noteFallBack(reason)
      return other
    }

    private fun noteFallBack(reason: IOException) =
      DiagnosticLog.log("rar", "libarchive could not read \"${file.name}\" (${reason.message}); junrar is reading it instead")

    @Synchronized
    override fun copy(entry: RarEntry, out: OutputStream, limit: Long) {
      val counting = CountingStream(out, Long.MAX_VALUE)
      var wrote = false
      val watched =
        object : OutputStream() {
          override fun write(b: Int) {
            wrote = true
            counting.write(b)
          }

          override fun write(b: ByteArray, off: Int, len: Int) {
            wrote = wrote || len > 0
            counting.write(b, off, len)
          }
        }
      byName?.let { names ->
        current.copy(names[entry.name] ?: throw IOException("This archive is damaged"), out, limit)
        return
      }
      try {
        current.copy(entry, watched, limit)
      } catch (e: IOException) {
        // Only switch when nothing has reached the caller yet, and only once.
        if (current.reader != "libarchive" || wrote || "too large" in e.message.orEmpty()) throw e
        // If junrar cannot do it either, what libarchive said is the answer.
        val other = try { Junrar(file) } catch (second: IOException) { throw e }
        val names = other.entries.associateBy { it.name }
        try {
          other.copy(names[entry.name] ?: throw e, out, limit)
        } catch (second: IOException) {
          other.close()
          throw e
        }
        noteFallBack(e)
        current.close()
        current = other
        byName = names
      }
    }

    @Synchronized override fun close() = current.close()
  }
}
