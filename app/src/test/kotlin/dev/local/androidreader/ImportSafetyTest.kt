package dev.local.androidreader

import dev.local.androidreader.diagnostics.LibraryCheck
import dev.local.androidreader.library.Importer
import dev.local.androidreader.library.RarFiles
import dev.local.androidreader.reader.RarPages
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/** An import that fails or is cut off must never leave a damaged comic in the library. */
class ImportSafetyTest {
  @get:Rule val tmp = TemporaryFolder()

  private val libraryTypes = setOf("cbz", "pdf", "epub")

  private fun File.names() = listFiles().orEmpty().map { it.name }.sorted()

  private fun rar(entries: Map<String, ByteArray>, damage: String? = null, solid: Boolean = false): File =
    TestRars.rar4(tmp.newFile(), entries, damage, solid)

  private val pageOne = ByteArray(50_000) { (it % 251).toByte() }
  private val pageTwo = ByteArray(70_000) { (it % 241).toByte() }

  private val comic = mapOf("Comic/10.jpg" to pageTwo, "Comic/9.jpg" to pageOne, "Comic/notes.txt" to byteArrayOf(1))

  @Test
  fun rarIsKeptAsItIsAndReadDirectly() {
    val library = tmp.newFolder("library")
    val source = rar(comic)
    val original = source.readBytes()
    // Whatever the download was called, a RAR is stored as a CBR.
    val added = Importer.import(source, library, "Some Comic.cbz")
    assertEquals(listOf("Some Comic.cbr"), library.names())
    assertArrayEquals(original, added.single().readBytes())

    RarPages(added.single()).use { pages ->
      // Reading order, not archive order, and only the images.
      assertEquals(2, pages.pageCount)
      assertArrayEquals(pageOne, pages.bytes(0))
      assertArrayEquals(pageTwo, pages.bytes(1))
      // Any page can be fetched again, in any order.
      assertArrayEquals(pageOne, pages.bytes(0))
    }
    assertEquals("Checked 1 files: all of them open", LibraryCheck.run(library).summary)
  }

  @Test
  fun rarThatCannotBeReadIsRefusedAtImport() {
    val library = tmp.newFolder("library")
    // Cut off in the middle of its second file, which is the first page in reading order.
    val cutOff = rar(comic).apply { writeBytes(readBytes().copyOf(pageTwo.size + 20_000)) }
    val error = assertThrows(IOException::class.java) { Importer.import(cutOff, library, "Bad.cbr") }
    assertTrue(error.message, error.message!!.startsWith("This archive is damaged"))
    assertThrows(IOException::class.java) { Importer.import(rar(mapOf("readme.txt" to byteArrayOf(1))), library, "No Pages.cbr") }
    assertEquals(emptyList<String>(), library.names())
  }

  @Test
  fun aPageLargerThanTheLimitIsNotUnpackedIntoMemory() {
    val file = rar(comic)
    for (reader in RarFiles.Reader.entries) {
      RarFiles.open(file, reader).use { archive ->
        val entry = archive.entries.first { it.name == "Comic/10.jpg" }
        assertArrayEquals(pageTwo, archive.bytes(entry, limit = pageTwo.size.toLong()))
        assertThrows(reader.name, IOException::class.java) { archive.bytes(entry, limit = pageTwo.size - 1L) }
      }
    }
  }

  @Test
  fun solidRarIsRewrittenAsACompleteCbz() {
    val library = tmp.newFolder("library")
    val solid = rar(mapOf("Comic/02.jpg" to pageTwo, "Comic/01.jpg" to pageOne, "Comic/notes.txt" to byteArrayOf(1)), solid = true)
    // The reader itself refuses it: its pages cannot be fetched out of order.
    assertThrows(IOException::class.java) { RarPages(solid) }
    val added = Importer.import(solid, library, "Some Comic.cbr")
    assertEquals(listOf("Some Comic.cbz"), added.map { it.name })
    assertEquals(listOf("Some Comic.cbz"), library.names())
    ZipFile(added.single()).use { zip ->
      assertEquals(setOf("Comic/01.jpg", "Comic/02.jpg"), zip.entries().asSequence().map { it.name }.toSet())
      assertArrayEquals(pageOne, zip.getInputStream(zip.getEntry("Comic/01.jpg")).readBytes())
      assertArrayEquals(pageTwo, zip.getInputStream(zip.getEntry("Comic/02.jpg")).readBytes())
    }
  }

  @Test
  fun solidRarThatFailsPartWayLeavesNothingInTheLibrary() {
    val library = tmp.newFolder("library")
    val broken = rar(mapOf("01.jpg" to pageOne, "02.jpg" to pageTwo), damage = "02.jpg", solid = true)
    assertThrows(IOException::class.java) { Importer.import(broken, library, "Broken Comic.cbr") }
    assertEquals(emptyList<String>(), library.names())
  }

  @Test
  fun aFileHasItsLibraryNameOnlyOnceItIsComplete() {
    val library = tmp.newFolder("library")
    val added =
      Importer.writeInto(library, "Comic.cbz") { out ->
        out.writeText("first half")
        // Stopping the app at this moment must leave nothing the library would show.
        assertEquals(1, library.names().size)
        assertTrue(library.names().none { it.substringAfterLast('.') in libraryTypes })
        out.appendText(", second half")
      }
    assertEquals(listOf("Comic.cbz"), library.names())
    assertEquals("first half, second half", added.readText())

    // A second file of the same name does not replace the first.
    assertEquals("Comic (2).cbz", Importer.writeInto(library, "Comic.cbz") { it.writeText("another") }.name)
    assertEquals("first half, second half", File(library, "Comic.cbz").readText())
  }

  @Test
  fun aWriteThatFailsLeavesNothingBehind() {
    val library = tmp.newFolder("library")
    assertThrows(IOException::class.java) {
      Importer.writeInto(library, "Comic.cbz") { out ->
        out.writeText("partial")
        throw IOException("No space left on device")
      }
    }
    assertEquals(emptyList<String>(), library.names())
  }

  @Test
  fun leftoversFromInterruptedImportsAreRemovedOnceStale() {
    val library = tmp.newFolder("library")
    val day = 24L * 60 * 60 * 1000
    val now = 100 * day
    fun file(name: String, age: Long) = File(library, name).apply { writeText("x"); setLastModified(now - age) }
    file("importing123.tmp", 2 * day)
    file("bundle456.tmp", 2 * day)
    file("importing789.tmp", 60_000) // may still be in use
    file("Old Comic.cbz", 30 * day)

    assertEquals(listOf("bundle456.tmp", "importing123.tmp"), Importer.removeLeftovers(library, now = now).sorted())
    assertEquals(listOf("Old Comic.cbz", "importing789.tmp"), library.names())
  }
}
