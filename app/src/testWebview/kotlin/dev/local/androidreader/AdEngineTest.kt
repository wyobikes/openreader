package dev.local.androidreader

import dev.local.androidreader.browser.AdEngine
import dev.local.androidreader.browser.AdEngine.Verdict.BLOCK
import dev.local.androidreader.browser.AdEngine.Verdict.EXCEPTION
import dev.local.androidreader.browser.AdEngine.Verdict.NO_MATCH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Runs the real engine, through a build of the bridge made for this computer. */
class AdEngineTest {
  @get:Rule val tmp = TemporaryFolder()

  private val rules =
    """
    [Adblock Plus 2.0]
    ! Title: test list
    ||ads.example^
    /banners/*/tracking.
    ||tracker.example^${'$'}third-party
    ||media.example^${'$'}script
    @@||ads.example/allowed.js
    comics.example##.sponsored-box
    comics.example###top-ad
    ##.generic-ad-slot
    ###ad-leaderboard
    comics.example#@#.generic-ad-slot
    """.trimIndent()

  private fun engine(vararg lists: String = arrayOf(rules)): AdEngine =
    AdEngine.build(lists.map { text -> tmp.newFile().apply { writeText(text) } })!!

  private val page = "https://comics.example/read/1"

  @Test
  fun theBridgeLoads() {
    assertTrue("the Rust bridge for this computer should have been built by the Gradle build", AdEngine.available)
  }

  @Test
  fun blocksByDomainPathAndPartyAndHonoursExceptions() {
    engine().use { engine ->
      assertEquals(BLOCK, engine.check("https://cdn.ads.example/x.js", page, "script"))
      assertEquals(BLOCK, engine.check("https://static.comics.example/banners/2026/tracking.gif", page, "image"))
      assertEquals(NO_MATCH, engine.check("https://static.comics.example/pages/001.jpg", page, "image"))
      // Only when another site asks for it.
      assertEquals(BLOCK, engine.check("https://tracker.example/t.js", page, "script"))
      assertEquals(NO_MATCH, engine.check("https://tracker.example/t.js", "https://tracker.example/", "script"))
      // Only that kind of request.
      assertEquals(BLOCK, engine.check("https://media.example/player.js", page, "script"))
      assertEquals(NO_MATCH, engine.check("https://media.example/cover.jpg", page, "image"))
      // An exception rule wins over the rule it was written for.
      assertEquals(EXCEPTION, engine.check("https://ads.example/allowed.js", page, "script"))
      // Rubbish in, nothing blocked.
      assertEquals(NO_MATCH, engine.check("not a url", page, "script"))
    }
  }

  @Test
  fun saysWhatToHideOnAPage() {
    engine().use { engine ->
      val here = engine.cosmetics(page)!!
      assertEquals(listOf("#top-ad", ".sponsored-box"), here.hide)
      assertEquals(listOf(".generic-ad-slot"), here.exceptions)
      assertEquals("", here.script)
      assertFalse(here.genericHide)
      assertEquals(emptyList<String>(), engine.cosmetics("https://elsewhere.example/")!!.hide)

      // General rules are looked up by the class and id names a page actually uses.
      val names = listOf("generic-ad-slot", "article", "nav")
      assertEquals(listOf("#ad-leaderboard", ".generic-ad-slot"), engine.genericSelectors(names, listOf("ad-leaderboard", "main"), emptyList()))
      // ...except those the lists switch off for this page.
      assertEquals(listOf("#ad-leaderboard"), engine.genericSelectors(names, listOf("ad-leaderboard"), here.exceptions))
      assertEquals(emptyList<String>(), engine.genericSelectors(listOf("article"), listOf("main"), emptyList()))
    }
  }

  @Test
  fun severalListsAreCombinedAndASavedEngineGivesTheSameAnswers() {
    val saved =
      engine(rules, "||second-list.example^\n").use { engine ->
        assertEquals(BLOCK, engine.check("https://second-list.example/a.js", page, "script"))
        engine.serialize()!!
      }
    assertTrue(saved.size > 100)
    AdEngine.load(saved)!!.use { engine ->
      assertEquals(BLOCK, engine.check("https://cdn.ads.example/x.js", page, "script"))
      assertEquals(BLOCK, engine.check("https://second-list.example/a.js", page, "script"))
      assertEquals(EXCEPTION, engine.check("https://ads.example/allowed.js", page, "script"))
      assertEquals(listOf("#top-ad", ".sponsored-box"), engine.cosmetics(page)!!.hide)
    }
    // Data that is not a saved engine is refused.
    assertNull(AdEngine.load(ByteArray(64) { it.toByte() }))
    assertNull(AdEngine.load(ByteArray(0)))
  }

  @Test
  fun aClosedEngineAnswersHarmlessly() {
    val engine = engine()
    engine.close()
    engine.close()
    assertEquals(NO_MATCH, engine.check("https://cdn.ads.example/x.js", page, "script"))
    assertNull(engine.cosmetics(page))
    assertEquals(emptyList<String>(), engine.genericSelectors(listOf("generic-ad-slot"), emptyList(), emptyList()))
    assertNull(engine.serialize())
  }

  @Test
  fun aMissingOrUnreadableListIsSkipped() {
    val good = tmp.newFile().apply { writeText("||ads.example^\n") }
    val engine = AdEngine.build(listOf(java.io.File(tmp.root, "missing.txt"), good, tmp.newFile().apply { writeBytes(ByteArray(2000) { (it * 31).toByte() }) }))
    assertNotNull(engine)
    engine!!.use { assertEquals(BLOCK, it.check("https://ads.example/x.js", page, "script")) }
  }

  @Test
  fun manyThreadsCanAskAtOnce() {
    engine().use { engine ->
      val pool = Executors.newFixedThreadPool(8)
      val results =
        (1..8).map { thread ->
          pool.submit<Int> { (1..2000).count { engine.check("https://cdn$it.ads.example/x$thread.js", page, "script") == BLOCK } }
        }
      assertEquals(List(8) { 2000 }, results.map { it.get(60, TimeUnit.SECONDS) })
      pool.shutdown()
    }
  }
}
