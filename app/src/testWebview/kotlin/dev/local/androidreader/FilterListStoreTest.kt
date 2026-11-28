package dev.local.androidreader

import dev.local.androidreader.browser.AdEngine.Verdict.BLOCK
import dev.local.androidreader.browser.AdEngine.Verdict.NO_MATCH
import dev.local.androidreader.browser.FilterListStore
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FilterListStoreTest {
  @get:Rule val tmp = TemporaryFolder()
  private val server = MockWebServer()

  @Before fun start() = server.start()

  @After fun stop() = server.close()

  private fun list(vararg domains: String) =
    "[Adblock Plus 2.0]\n! Title: test\n" + (1..80).joinToString("\n") { "||filler$it.example^" } + "\n" + domains.joinToString("\n") { "||$it^" } + "\n"

  private fun store(dir: File, vararg ids: String) =
    FilterListStore(dir, OkHttpClient(), ids.map { FilterListStore.Source(it, "List $it", server.url("/$it").toString()) })

  private val page = "https://comics.example/"

  private fun FilterListStore.blocks(domain: String) = engine!!.check("https://$domain/x.js", page, "script") == BLOCK

  @Test
  fun downloadsBuildsAndThenStartsFromTheSavedEngineWithoutTheNetwork() = runBlocking {
    val dir = File(tmp.root, "adblock")
    server.enqueue(MockResponse.Builder().body(list("one.example")).build())
    server.enqueue(MockResponse.Builder().body(list("two.example")).build())
    val store = store(dir, "a", "b")
    store.load()
    assertNull(store.engine)
    assertTrue(store.describe().startsWith("No filter engine yet. List a: never downloaded; List b: never downloaded"))
    assertTrue(store.refresh())
    assertTrue(store.blocks("one.example") && store.blocks("two.example"))
    assertEquals(NO_MATCH, store.engine!!.check("https://fine.example/x.js", page, "script"))
    assertEquals(listOf("engine.bin", "engine.from", "filters-a.txt", "filters-b.txt"), dir.list()!!.sorted())

    val reopened = store(dir, "a", "b")
    reopened.load()
    assertTrue(reopened.blocks("one.example") && reopened.blocks("two.example"))
    assertFalse(reopened.refresh())
    assertEquals(2, server.requestCount)
    assertTrue(reopened.describe(), Regex("""Filter engine ready\. List a: \d KB, updated 0 h ago; List b: \d KB, updated 0 h ago""").matches(reopened.describe()))
  }

  @Test
  fun aSavedEngineThatNoLongerMatchesTheListsIsRebuiltFromThem() = runBlocking {
    val dir = File(tmp.root, "adblock")
    server.enqueue(MockResponse.Builder().body(list("one.example")).build())
    store(dir, "a").apply { load(); refresh() }
    // The list changes behind the saved engine's back, and the saved engine is damaged as well.
    File(dir, "filters-a.txt").writeText(list("changed.example"))
    File(dir, "engine.bin").writeBytes(ByteArray(500) { 7 })
    val reopened = store(dir, "a")
    reopened.load()
    assertNotNull(reopened.engine)
    assertTrue(reopened.blocks("changed.example"))
    assertFalse(reopened.blocks("one.example"))
  }

  @Test
  fun aListThatCannotBeFetchedKeepsItsOldCopyAndTheOthersStillUpdate() = runBlocking {
    val dir = File(tmp.root, "adblock")
    server.enqueue(MockResponse.Builder().body(list("old-a.example")).build())
    server.enqueue(MockResponse.Builder().body(list("old-b.example")).build())
    val store = store(dir, "a", "b")
    store.load()
    store.refresh()
    val later = System.currentTimeMillis() + 4L * 24 * 60 * 60 * 1000

    server.enqueue(MockResponse.Builder().body("<html>rate limited</html>").build())
    server.enqueue(MockResponse.Builder().body(list("new-b.example")).build())
    assertTrue(store.refresh(now = later))
    assertTrue(store.blocks("old-a.example") && store.blocks("new-b.example"))
    assertFalse(store.blocks("old-b.example"))
    assertTrue(store.describe(later), Regex("""List a: \d KB, updated 96 h ago, last update failed \(list looked wrong \(0 rules\)\)""").containsMatchIn(store.describe(later)))

    // Not asked again straight away; asked again, and fixed, some hours later.
    val before = server.requestCount
    assertFalse(store.refresh(now = later + 60_000))
    assertEquals(before, server.requestCount)
    server.enqueue(MockResponse.Builder().body(list("new-a.example")).build())
    assertTrue(store.refresh(now = later + 7L * 60 * 60 * 1000))
    assertTrue(store.blocks("new-a.example"))
    assertFalse(store.describe(later + 7L * 60 * 60 * 1000).contains("failed"))
    assertEquals(listOf("engine.bin", "engine.from", "filters-a.txt", "filters-b.txt"), dir.list()!!.sorted())
  }

  @Test
  fun theDefaultListsAreUBlockOriginsDefaultsFromGitHub() {
    assertEquals(7, FilterListStore.DEFAULT_SOURCES.size)
    assertTrue(FilterListStore.DEFAULT_SOURCES.all { it.url.startsWith("https://raw.githubusercontent.com/uBlockOrigin/uAssetsCDN/main/") })
  }
}
