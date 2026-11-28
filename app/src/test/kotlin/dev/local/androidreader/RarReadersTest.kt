package dev.local.androidreader

import dev.local.androidreader.diagnostics.DiagnosticLog
import dev.local.androidreader.diagnostics.LibraryCheck
import dev.local.androidreader.library.Importer
import dev.local.androidreader.library.NativeArchive
import dev.local.androidreader.library.RarFiles
import dev.local.androidreader.library.RarFiles.Reader.JUNRAR
import dev.local.androidreader.library.RarFiles.Reader.LIBARCHIVE
import dev.local.androidreader.library.RarInfo
import dev.local.androidreader.reader.RarPages
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** RAR files are read with libarchive; junrar is kept, for now, for what libarchive cannot read. */
class RarReadersTest {
  @get:Rule val tmp = TemporaryFolder()

  @After fun stopLogging() = DiagnosticLog.stop()

  private val one = ByteArray(50_000) { (it % 251).toByte() }
  private val two = ByteArray(70_000) { (it % 241).toByte() }
  private val three = ByteArray(300) { (it % 13).toByte() }
  private val comic = linkedMapOf("Comic/10.jpg" to two, "Comic/9.jpg" to one, "Comic/notes.txt" to byteArrayOf(1), "Comic/11.png" to three)

  @Test
  fun libarchiveIsBuiltIn() {
    assertTrue("the libarchive bridge for this computer should have been built by the Gradle build", NativeArchive.available)
    assertTrue(NativeArchive.version!!.startsWith("libarchive 3."))
  }

  @Test
  fun aRarSaysWhatItIsInItsFirstBytes() {
    assertEquals(RarInfo(4, isSolid = false, headersEncrypted = false), RarInfo.read(TestRars.rar4(tmp.newFile(), comic)))
    assertEquals(RarInfo(4, isSolid = true, headersEncrypted = false), RarInfo.read(TestRars.rar4(tmp.newFile(), comic, solid = true)))
    assertEquals(RarInfo(5, isSolid = false, headersEncrypted = false), RarInfo.read(TestRars.rar5(tmp.newFile(), comic)))
    assertEquals(RarInfo(5, isSolid = true, headersEncrypted = false), RarInfo.read(TestRars.rar5(tmp.newFile(), comic, solid = true)))
    // An old RAR whose list of files is locked says so in its first header.
    val locked = TestRars.rar4(tmp.newFile(), comic).apply { writeBytes(readBytes().also { it[10] = (it[10].toInt() or 0x80).toByte() }) }
    assertEquals(RarInfo(4, isSolid = false, headersEncrypted = true), RarInfo.read(locked))
    assertNull(RarInfo.read(tmp.newFile().apply { writeText("PK not a rar at all") }))
    assertNull(RarInfo.read(tmp.newFile()))
  }

  private fun pages(file: File, reader: RarFiles.Reader): Map<String, ByteArray> =
    RarFiles.open(file, reader).use { rar -> rar.entries.associate { it.name to rar.bytes(it) } }

  @Test
  fun bothReadersReadAnOldFormatRarTheSame() {
    val file = TestRars.rar4(tmp.newFile(), comic)
    for (reader in listOf(LIBARCHIVE, JUNRAR)) {
      val read = pages(file, reader)
      assertEquals(reader.name, comic.keys.toList(), read.keys.toList())
      comic.forEach { (name, bytes) -> assertArrayEquals("$reader $name", bytes, read[name]) }
    }
  }

  @Test
  fun libarchiveReadsTheCurrentFormat() {
    val file = TestRars.rar5(tmp.newFile(), comic)
    val read = pages(file, LIBARCHIVE)
    assertEquals(comic.keys.toList(), read.keys.toList())
    comic.forEach { (name, bytes) -> assertArrayEquals(name, bytes, read[name]) }
    RarFiles.open(file).use { rar ->
      assertEquals("libarchive", rar.reader)
      assertTrue(rar.readsInAnyOrder)
      assertFalse(rar.isPasswordProtected)
    }
  }

  @Test
  fun pagesCanBeFetchedInAnyOrderAndMoreThanOnce() {
    for (file in listOf(TestRars.rar4(tmp.newFile(), comic), TestRars.rar5(tmp.newFile(), comic))) {
      RarFiles.open(file, LIBARCHIVE).use { rar ->
        val byName = rar.entries.associateBy { it.name }
        // Backwards, forwards, the same one twice: each needs the archive walked from the front again.
        for (name in listOf("Comic/11.png", "Comic/10.jpg", "Comic/9.jpg", "Comic/9.jpg", "Comic/11.png", "Comic/10.jpg")) {
          assertArrayEquals(name, comic[name], rar.bytes(byName.getValue(name)))
        }
      }
      RarPages(file).use { pages ->
        assertEquals(3, pages.pageCount)
        assertArrayEquals(one, pages.bytes(0))
        assertArrayEquals(three, pages.bytes(2))
        assertArrayEquals(two, pages.bytes(1))
      }
    }
  }

  @Test
  fun anArchiveCutShortIsReportedNotReturned() {
    for (whole in listOf(TestRars.rar4(tmp.newFile(), comic), TestRars.rar5(tmp.newFile(), comic))) {
      // The first file survives; the second is cut off part-way.
      val file = tmp.newFile().apply { writeBytes(whole.readBytes().copyOf(two.size + 20_000)) }
      for (reader in RarFiles.Reader.entries) {
        val outcome = runCatching { pages(file, reader) }
        assertTrue("$reader ${outcome.exceptionOrNull()}", outcome.exceptionOrNull() is IOException)
      }
      assertThrows(IOException::class.java) { RarPages(file).use { it.bytes(0) } }
    }
  }

  /**
   * A known difference between the two libraries: libarchive does not check the checksum of a
   * page that is stored uncompressed (as most comic pages are), so a page whose bytes have been
   * altered is handed over as it is, where junrar refuses it. If this test starts failing,
   * libarchive has begun checking, and the note about it in the README can go.
   */
  @Test
  fun aPageWithAWrongChecksumIsRefusedByJunrarButPassedOnByLibarchive() {
    val file = TestRars.rar4(tmp.newFile(), comic, damage = "Comic/9.jpg")
    RarFiles.open(file, JUNRAR).use { rar ->
      assertThrows(IOException::class.java) { rar.bytes(rar.entries.first { it.name == "Comic/9.jpg" }) }
    }
    for (damaged in listOf(file, TestRars.rar5(tmp.newFile(), comic, damage = "Comic/9.jpg"))) {
      RarFiles.open(damaged, LIBARCHIVE).use { rar -> assertArrayEquals(one, rar.bytes(rar.entries.first { it.name == "Comic/9.jpg" })) }
    }
  }

  @Test
  fun whatIsNotARarIsRefusedByBoth() {
    val notRar = tmp.newFile().apply { writeBytes(ByteArray(5000) { (it * 7).toByte() }) }
    for (reader in RarFiles.Reader.entries) assertThrows(reader.name, IOException::class.java) { RarFiles.open(notRar, reader) }
    assertThrows(IOException::class.java) { RarFiles.open(notRar) }
    assertThrows(IOException::class.java) { RarFiles.open(File(tmp.root, "missing.cbr")) }
  }

  @Test
  fun junrarStepsInForAnOldSolidRarAndTheLogSaysSo() {
    DiagnosticLog.start(File(tmp.root, "log.txt"))
    val solid = TestRars.rar4(tmp.newFile("Old Solid.cbr"), comic, solid = true)
    // libarchive's reader for the old format does not do solid archives at all.
    val refusal = assertThrows(IOException::class.java) { RarFiles.open(solid, LIBARCHIVE) }
    assertEquals("This is an old-style solid RAR, which libarchive cannot read", refusal.message)

    RarFiles.open(solid).use { rar ->
      assertEquals("junrar", rar.reader)
      assertFalse(rar.readsInAnyOrder)
      val out = ByteArrayOutputStream()
      rar.entries.filter { Importer.isImage(it.name) }.forEach { rar.copy(it, out) }
      assertArrayEquals(two + one + three, out.toByteArray())
    }
    assertTrue(DiagnosticLog.text(), "[rar] libarchive could not read \"Old Solid.cbr\" (This is an old-style solid RAR, which libarchive cannot read); junrar is reading it instead" in DiagnosticLog.text())
  }

  @Test
  fun theLibraryCheckComparesTheTwoReaders() {
    DiagnosticLog.start(File(tmp.root, "log.txt"))
    val library = tmp.newFolder("library")
    TestRars.rar4(File(library, "Old Format.cbr"), comic)
    assertEquals("Checked 1 files: all of them open", LibraryCheck.run(library).summary)

    TestRars.rar5(File(library, "New Format.cbr"), comic)
    assertEquals("Checked 2 files: all of them open", LibraryCheck.run(library).summary)

    // A page junrar refuses and libarchive passes on shows up as a difference, not as a broken file.
    TestRars.rar4(File(library, "Altered Page.cbr"), comic, damage = "Comic/9.jpg")
    val report = LibraryCheck.run(library)
    assertEquals("Checked 3 files: all open, 1 read differently by the two RAR readers", report.summary)
    assertTrue(report.problems.single(), report.problems.single().startsWith("READERS DIFFER only libarchive can read this (junrar: This archive is damaged)"))
    assertTrue(report.problems.single(), "\"Altered Page.cbr\"" in report.problems.single())
  }
}
