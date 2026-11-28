package dev.local.androidreader

import dev.local.androidreader.browser.BlocklistStore
import dev.local.androidreader.browser.HostBlocklist
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HostBlocklistTest {
  @get:Rule val tmp = TemporaryFolder()
  private val server = MockWebServer()

  @Before fun start() = server.start()

  @After fun stop() = server.close()

  private val sample =
    """
    # Title: sample
    127.0.0.1 localhost
    0.0.0.0 0.0.0.0
    0.0.0.0 Ads.Example.com   # trailing comment
    127.0.0.1	tracker.net
    plain-domain.org
    ||adblock-style.io^
    ! adblock comment
    [Adblock Plus 2.0]
    0.0.0.0 not a domain!!
    com
    """.trimIndent()

  @Test
  fun parsesTheCommonListFormats() {
    val list = HostBlocklist.parse(sample.lineSequence())
    assertEquals(4, list.size)
    assertTrue(list.isBlocked("ads.example.com"))
    assertTrue(list.isBlocked("tracker.net"))
    assertTrue(list.isBlocked("plain-domain.org"))
    assertTrue(list.isBlocked("adblock-style.io"))
    assertFalse(list.isBlocked("localhost"))
  }

  @Test
  fun matchesSubdomainsButNotSiblingsOrParents() {
    val list = HostBlocklist.parse(sequenceOf("0.0.0.0 ads.example.com", "0.0.0.0 tracker.net"))
    assertTrue(list.isBlocked("cdn.ads.example.com"))
    assertTrue(list.isBlocked("ADS.EXAMPLE.COM."))
    assertTrue(list.isBlocked("a.b.tracker.net"))
    assertFalse(list.isBlocked("example.com"))
    assertFalse(list.isBlocked("www.example.com"))
    assertFalse(list.isBlocked("notads.example.com"))
    assertFalse(list.isBlocked("mytracker.net"))
    assertFalse(list.isBlocked("net"))
  }

  private fun bigList(extra: String) = (1..1200).joinToString("\n") { "0.0.0.0 ad$it.example" } + "\n0.0.0.0 $extra\n"

  private fun source(id: String) = BlocklistStore.Source(id, "List $id", server.url("/$id").toString())

  private fun store(dir: File, vararg ids: String) = BlocklistStore(dir, OkHttpClient(), ids.map(::source))

  @Test
  fun aLargeListStaysSmallAndSurvivesBeingSaved() {
    val domains = (1..200_000).map { "ads$it.network${it % 977}.example" }
    val list = HostBlocklist.parse(domains.asSequence() + domains.take(500).asSequence())
    assertEquals(200_000, list.size)
    val file = File(tmp.root, "list.bin")
    list.write(file)
    // Eight bytes a domain, however long its name.
    assertEquals(12L + 8L * 200_000, file.length())
    val reread = HostBlocklist.read(file)!!
    assertEquals(200_000, reread.size)
    assertTrue(domains.all { reread.isBlocked(it) } && reread.isBlocked("cdn.ads7.network7.example"))
    assertFalse(reread.isBlocked("network7.example") || reread.isBlocked("example") || reread.isBlocked("ads200001.network0.example"))

    // Anything that is not a saved list is refused, not half-read.
    assertEquals(null, HostBlocklist.read(File(tmp.root, "missing.bin")))
    assertEquals(null, HostBlocklist.read(tmp.newFile("text.bin").apply { writeText("0.0.0.0 ads.example\n".repeat(100)) }))
    assertEquals(null, HostBlocklist.read(tmp.newFile("cut.bin").apply { writeBytes(file.readBytes().copyOf(4000)) }))
  }

  @Test
  fun mergedListsBlockWhatAnyOfThemLists() {
    val merged = HostBlocklist.merge(listOf(HostBlocklist.parse(sequenceOf("a.example", "shared.example")), HostBlocklist.parse(sequenceOf("||b.example^", "shared.example"))))
    assertEquals(3, merged.size)
    assertTrue(merged.isBlocked("a.example") && merged.isBlocked("x.b.example") && merged.isBlocked("shared.example"))
    assertEquals(0, HostBlocklist.merge(emptyList()).size)
  }

  @Test
  fun storeDownloadsEachListOnceThenReadsFromDisk() = runBlocking {
    val dir = File(tmp.root, "adblock")
    server.enqueue(MockResponse.Builder().body(bigList("first.example")).build())
    server.enqueue(MockResponse.Builder().body(bigList("second.example")).build())
    val store = store(dir, "one", "two")
    store.ensureLoaded()
    assertTrue(store.isBlocked("first.example") && store.isBlocked("second.example"))
    assertEquals(1202, store.size)
    assertEquals(listOf(1201, 1201), store.status().map { it.domains })
    assertTrue(store.describe().startsWith("1202 ad domains in use. List one: 1201 domains, updated 0 h ago; List two: 1201 domains"))

    // A fresh store with recent files must not touch the network, and needs none to be ready.
    val reopened = store(dir, "one", "two")
    reopened.load()
    assertTrue(reopened.isBlocked("sub.first.example") && reopened.isBlocked("second.example"))
    assertFalse(reopened.refresh())
    assertEquals(2, server.requestCount)
    // Nothing but the two compact lists is left on disk.
    assertEquals(listOf("blocklist-one.bin", "blocklist-two.bin"), dir.list()!!.sorted())
  }

  @Test
  fun aListThatCannotBeFetchedKeepsItsOldCopyAndDoesNotHoldBackTheOthers() = runBlocking {
    val dir = File(tmp.root, "adblock")
    server.enqueue(MockResponse.Builder().body(bigList("old-one.example")).build())
    server.enqueue(MockResponse.Builder().body(bigList("old-two.example")).build())
    store(dir, "one", "two").ensureLoaded()
    val eightDays = System.currentTimeMillis() + 8L * 24 * 60 * 60 * 1000

    // An error page instead of the first list; the second updates normally.
    val store = store(dir, "one", "two")
    server.enqueue(MockResponse.Builder().body("<html>rate limited</html>").build())
    server.enqueue(MockResponse.Builder().body(bigList("new-two.example")).build())
    store.ensureLoaded(now = eightDays)
    assertTrue(store.isBlocked("old-one.example") && store.isBlocked("new-two.example"))
    assertFalse(store.isBlocked("old-two.example"))
    val failed = store.status().first()
    assertEquals("list looked wrong (0 entries)", failed.lastError)
    assertTrue(store.describe(eightDays).contains("List one: 1201 domains, updated 192 h ago, last update failed (list looked wrong (0 entries))"))

    // The failed list is not asked for again straight away, but is once some hours have passed.
    val before = server.requestCount
    store.refresh(now = eightDays + 60_000)
    assertEquals(before, server.requestCount)
    server.enqueue(MockResponse.Builder().code(500).build())
    store.refresh(now = eightDays + 7L * 60 * 60 * 1000)
    assertEquals("HTTP 500", store.status().first().lastError)
    server.enqueue(MockResponse.Builder().body(bigList("new-one.example")).build())
    assertTrue(store.refresh(now = eightDays + 14L * 60 * 60 * 1000))
    assertTrue(store.isBlocked("new-one.example"))
    assertFalse(store.isBlocked("old-one.example"))
    assertEquals(null, store.status().first().lastError)
    assertEquals(listOf("blocklist-one.bin", "blocklist-two.bin"), dir.list()!!.sorted())
  }

  @Test
  fun worksOfflineWithNoSavedListAndSaysSo() = runBlocking {
    server.close()
    val store = BlocklistStore(File(tmp.root, "none"), OkHttpClient(), listOf(BlocklistStore.Source("x", "List x", "http://127.0.0.1:1/hosts")))
    store.ensureLoaded()
    assertFalse(store.isBlocked("ads.example.com"))
    assertEquals(0, store.size)
    assertTrue(store.describe().startsWith("0 ad domains in use. List x: 0 domains, never downloaded, last update failed ("))
  }

  @Test
  fun theListsShippedAsDefaultsAreTheThreeDomainListsOnGitHub() {
    assertEquals(listOf("stevenblack", "hagezi-pro", "hagezi-popups"), BlocklistStore.DEFAULT_SOURCES.map { it.id })
    assertTrue(BlocklistStore.DEFAULT_SOURCES.all { it.url.startsWith("https://raw.githubusercontent.com/") })
  }
}
