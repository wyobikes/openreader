package dev.local.androidreader

import dev.local.androidreader.diagnostics.DiagnosticLog
import dev.local.androidreader.diagnostics.LibraryCheck
import dev.local.androidreader.diagnostics.LogFile
import dev.local.androidreader.download.Downloader
import dev.local.androidreader.library.Importer
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DiagnosticsTest {
  @get:Rule val tmp = TemporaryFolder()

  @After fun stopLogging() = DiagnosticLog.stop()

  private fun zip(file: File, entries: Map<String, ByteArray>): File {
    ZipOutputStream(file.outputStream()).use { out ->
      entries.forEach { (name, bytes) ->
        out.putNextEntry(ZipEntry(name))
        out.write(bytes)
        out.closeEntry()
      }
    }
    return file
  }

  private val pages = mapOf("01.jpg" to ByteArray(4000) { it.toByte() }, "02.jpg" to ByteArray(4000) { (it * 7).toByte() })

  /** A CBZ whose end was never written, as left by an import or download that was cut off. */
  private fun cutOffZip(file: File): File {
    val whole = zip(file, pages).readBytes()
    file.writeBytes(whole.copyOf(whole.size / 2))
    return file
  }

  @Test
  fun logFileKeepsOnlyItsNewestLines() {
    val file = File(tmp.root, "logs/log.txt")
    val log = LogFile(file, maxBytes = 2000, now = { 0L })
    repeat(200) { log.append("test", "entry number $it") }
    val text = log.read()
    assertTrue(file.length() <= 2000)
    assertTrue(text.startsWith("(older entries dropped)\n"))
    assertTrue(text.trimEnd().endsWith("[test] entry number 199"))
    assertFalse("entry number 0\n" in text)
    // Every kept line is whole: a timestamp, the tag, then the message.
    assertTrue(text.trimEnd().lines().drop(1).all { Regex("""\d\d-\d\d \d\d:\d\d:\d\d\.\d{3} \[test] entry number \d+""").matches(it) })
    log.clear()
    assertEquals("", log.read())
  }

  @Test
  fun doesNothingUntilStartedAndNeverThrows() {
    DiagnosticLog.log("test", "ignored")
    assertEquals("", DiagnosticLog.text())
    // A log that cannot be written (its folder is really a file) must not break the caller.
    DiagnosticLog.start(File(tmp.newFile("blocker"), "log.txt"))
    DiagnosticLog.log("test", "also ignored")
    assertEquals("", DiagnosticLog.text())
  }

  @Test
  fun describesFilesByTheirContentsNotTheirNames() {
    val good = zip(tmp.newFile("good.cbr"), pages)
    assertTrue(DiagnosticLog.describe(good), "= ZIP, ZIP end record 22 bytes from the end" in DiagnosticLog.describe(good))

    val cut = cutOffZip(tmp.newFile("cut.cbz"))
    assertTrue(DiagnosticLog.describe(cut), "= ZIP, ZIP end record missing" in DiagnosticLog.describe(cut))

    val rar = tmp.newFile("really-rar.cbz").apply { writeBytes(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x00, 0x33, 1, 2, 3)) }
    assertTrue(DiagnosticLog.describe(rar), "11 bytes, starts [52 61 72 21 1a 07 00 33] = RAR version 4" in DiagnosticLog.describe(rar))

    assertTrue("= empty file" in DiagnosticLog.describe(tmp.newFile("empty.cbz")))
    assertEquals("\"gone.cbz\" (missing)", DiagnosticLog.describe(File(tmp.root, "gone.cbz")))
  }

  @Test
  fun linksAreCutDownToTheirHost() {
    assertEquals("files.example.org", DiagnosticLog.host("https://user:pw@files.example.org/dl/Comic.cbr?token=SECRET#x"))
    assertEquals("(link on files.example.org)", DiagnosticLog.label("https://files.example.org/dl?token=SECRET"))
    assertEquals("Comic 001", DiagnosticLog.label("Comic 001"))
    assertEquals("(unknown host)", DiagnosticLog.host("not a link"))
  }

  @Test
  fun errorsAreLoggedWithTheirCause() {
    DiagnosticLog.start(File(tmp.root, "log.txt"))
    DiagnosticLog.error("reader", "Could not open it", IOException("outer", IllegalStateException("inner")))
    val text = DiagnosticLog.text()
    assertTrue(text, "[reader] Could not open it\n    java.io.IOException: outer\n      at " in text)
    assertTrue(text, "    caused by java.lang.IllegalStateException: inner" in text)
  }

  @Test
  fun downloadsAreLoggedWithoutTheirAddressOrSignIn() {
    DiagnosticLog.start(File(tmp.root, "log.txt"))
    MockWebServer().use { server ->
      server.start()
      server.enqueue(MockResponse.Builder().body("PK-not-really").addHeader("Content-Type", "application/x-cbr").build())
      val url = server.url("/private/folder/Comic.cbr?token=SECRETTOKEN").toString()
      Downloader(OkHttpClient()).download(url, File(tmp.root, "out"), headers = mapOf("Cookie" to "session=SECRETCOOKIE", "Authorization" to "Basic SECRETAUTH"))
    }
    val text = DiagnosticLog.text()
    assertTrue(text, "answered HTTP 200, type application/x-cbr, length 13, asked to resume from byte 0" in text)
    assertTrue(text, "received 13 bytes in all (expected 13), resumed=false" in text)
    for (secret in listOf("SECRET", "token", "private", "folder", "Cookie", "session", "Authorization")) assertFalse("$secret leaked into:\n$text", secret in text)
  }

  @Test
  fun importsAreLoggedFromArrivalToLibrary() {
    DiagnosticLog.start(File(tmp.root, "log.txt"))
    val library = tmp.newFolder("library")
    Importer.import(zip(tmp.newFile("download1"), pages), library, "Mislabelled 001.cbr")
    assertThrows(IOException::class.java) { Importer.import(cutOffZip(tmp.newFile("download2")), library, "Cut Off 002.cbr") }

    val text = DiagnosticLog.text()
    assertTrue(text, "[import] \"Mislabelled 001.cbr\" arrived as \"download1\"" in text)
    assertTrue(text, "[import] \"Mislabelled 001\" is a ZIP with 2 files: 2 page images, 0 comics inside" in text)
    assertTrue(text, "added to the library as:\n    \"Mislabelled 001.cbz\"" in text)
    assertTrue(text, "[import] \"Cut Off 002.cbr\" could not be imported\n    java.util.zip.ZipException" in text)
    assertTrue(text, "= ZIP, ZIP end record missing" in text)
  }

  @Test
  fun libraryCheckFindsFilesThatWillNotOpen() {
    DiagnosticLog.start(File(tmp.root, "log.txt"))
    val library = tmp.newFolder("library")
    assertEquals("The library folder is empty", LibraryCheck.run(library).summary)

    zip(File(library, "Fine.cbz"), pages)
    zip(File(library, "Book.epub"), mapOf("META-INF/container.xml" to byteArrayOf(1)))
    File(library, "Doc.pdf").writeText("%PDF-1.7 ...")
    assertEquals("Checked 3 files: all of them open", LibraryCheck.run(library).summary)

    cutOffZip(File(library, "Broken.cbz"))
    zip(File(library, "No Pages.cbz"), mapOf("readme.txt" to byteArrayOf(1)))
    File(library, "bundle123.tmp").writeBytes(ByteArray(10))
    val report = LibraryCheck.run(library)
    assertEquals("Checked 6 files: 3 with a problem", report.summary)
    assertTrue(report.problems[0], report.problems[0].startsWith("PROBLEM cannot be opened: java.util.zip.ZipException"))
    assertTrue(report.problems[0], "\"Broken.cbz\"" in report.problems[0] && "ZIP end record missing" in report.problems[0])
    assertTrue(report.problems[1], report.problems[1].startsWith("PROBLEM leftover file") && "\"bundle123.tmp\"" in report.problems[1])
    assertTrue(report.problems[2], report.problems[2].startsWith("PROBLEM no page images among 1 entries"))
    assertTrue(Regex("""Checked 6 files: 3 with a problem \(\d+ MB free\)""").containsMatchIn(DiagnosticLog.text()))
  }
}
