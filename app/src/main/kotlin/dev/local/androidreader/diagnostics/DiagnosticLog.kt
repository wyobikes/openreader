package dev.local.androidreader.diagnostics

import java.io.File
import java.io.RandomAccessFile
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A text file that only ever keeps its most recent lines: when it passes [maxBytes] the oldest
 * half is dropped, so it cannot grow without bound.
 */
class LogFile(
  private val file: File,
  private val maxBytes: Long = 96 * 1024,
  private val now: () -> Long = System::currentTimeMillis,
) {
  private val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

  @Synchronized
  fun append(tag: String, message: String) {
    file.parentFile?.mkdirs()
    // Continuation lines are indented so one entry stays recognisable as one entry.
    val body = message.trimEnd().replace("\r", "").replace("\n", "\n    ")
    file.appendText("${stamp.format(Date(now()))} [$tag] $body\n")
    if (file.length() > maxBytes) trim()
  }

  private fun trim() {
    val bytes = file.readBytes()
    val from = (bytes.size - maxBytes / 2).toInt().coerceAtLeast(0)
    // Cut at a line break so the kept part starts with a whole line.
    val lineStart = (from until bytes.size).firstOrNull { bytes[it] == '\n'.code.toByte() }?.plus(1) ?: bytes.size
    file.outputStream().use {
      it.write("(older entries dropped)\n".toByteArray())
      it.write(bytes, lineStart, bytes.size - lineStart)
    }
  }

  @Synchronized fun read(): String = if (file.exists()) file.readText() else ""

  @Synchronized
  fun clear() {
    file.delete()
  }
}

/**
 * A record of what the app did with files, kept so a problem can be diagnosed afterwards.
 *
 * It lives in the app's private storage and is never sent anywhere; it only leaves the phone if
 * the user copies it from the log screen. It holds file names, sizes and the host names of
 * download sites. It must never hold passwords, API keys, cookies, request headers, or the path
 * and query of a URL (which can carry a sign-in token): log [host] instead of a URL.
 *
 * Until [start] is called (as in unit tests) every call does nothing.
 */
object DiagnosticLog {
  @Volatile private var sink: LogFile? = null

  fun start(file: File) {
    sink = LogFile(file)
  }

  /** Turns logging back off; used by tests so one test's log does not catch another's activity. */
  fun stop() {
    sink = null
  }

  /** Logging must never be the reason something fails, so every error here is swallowed. */
  fun log(tag: String, message: String) {
    val target = sink ?: return
    runCatching { target.append(tag, message) }
  }

  fun error(tag: String, message: String, error: Throwable) = log(tag, "$message\n${describe(error)}")

  fun text(): String = runCatching { sink?.read() }.getOrNull().orEmpty()

  fun clear() {
    runCatching { sink?.clear() }
  }

  /** The exception, what caused it, and the first few places it passed through. */
  fun describe(error: Throwable): String = buildString {
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth < 4) {
      if (depth > 0) append("\ncaused by ")
      append(current.javaClass.name).append(": ").append(current.message ?: "(no message)")
      current.stackTrace.take(if (depth == 0) 8 else 3).forEach { append("\n  at ").append(it) }
      current = current.cause?.takeIf { it !== current }
      depth++
    }
  }

  /** Roughly how much room is left where [dir] is. Only a figure for the log; nothing is decided by it. */
  @Suppress("UsableSpace")
  fun freeSpace(dir: File): String = "${dir.usableSpace / (1024 * 1024)} MB free"

  /** A title as shown to the user, except that a title which is really a link is cut down to its host. */
  fun label(title: String): String = if ("://" in title) "(link on ${host(title)})" else title

  /** Only the server name of a URL: the rest can identify the user or carry a sign-in token. */
  fun host(url: String): String = runCatching { URI(url).host }.getOrNull() ?: "(unknown host)"

  /**
   * What a file really is, judged by its contents instead of its name: its size, its first
   * bytes, and whether the record that must end every ZIP (and so every CBZ and EPUB) is there.
   */
  fun describe(file: File): String {
    if (!file.exists()) return "\"${file.name}\" (missing)"
    return runCatching {
        val size = file.length()
        val head = ByteArray(8)
        val tail: ByteArray
        val headLength: Int
        RandomAccessFile(file, "r").use { raf ->
          headLength = raf.read(head).coerceAtLeast(0)
          // The ZIP end record sits in the last 22 bytes plus a comment of at most 65535 bytes.
          tail = ByteArray(minOf(size, 22L + 65535).toInt())
          raf.seek(size - tail.size)
          raf.readFully(tail)
        }
        val hex = head.take(headLength).joinToString(" ") { "%02x".format(it) }
        val kind = kindOf(head, headLength)
        val end = (tail.size - 22 downTo 0).firstOrNull { i ->
          tail[i] == 0x50.toByte() && tail[i + 1] == 0x4b.toByte() && tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
        }
        val zipEnd = if (end == null) "ZIP end record missing" else "ZIP end record ${tail.size - end} bytes from the end"
        "\"${file.name}\" $size bytes, starts [$hex] = $kind, $zipEnd"
      }
      .getOrElse { "\"${file.name}\" ${file.length()} bytes (could not be read: ${it.javaClass.simpleName})" }
  }

  private fun kindOf(head: ByteArray, length: Int): String {
    fun startsWith(vararg bytes: Int) = length >= bytes.size && bytes.indices.all { head[it] == bytes[it].toByte() }
    return when {
      length == 0 -> "empty file"
      startsWith(0x50, 0x4b, 0x03, 0x04) -> "ZIP"
      startsWith(0x50, 0x4b) -> "ZIP (unusual start)"
      startsWith(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x01) -> "RAR version 5"
      startsWith(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x00) -> "RAR version 4"
      startsWith(0x52, 0x61, 0x72, 0x21) -> "RAR"
      startsWith(0x25, 0x50, 0x44, 0x46) -> "PDF"
      startsWith(0x37, 0x7a, 0xbc, 0xaf) -> "7-Zip"
      startsWith(0x3c) -> "text or a web page, not an archive"
      startsWith(0x1f, 0x8b) -> "gzip"
      startsWith(0xff, 0xd8) -> "a single JPEG image"
      startsWith(0x89, 0x50, 0x4e, 0x47) -> "a single PNG image"
      else -> "unknown"
    }
  }
}
