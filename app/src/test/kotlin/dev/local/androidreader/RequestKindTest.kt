package dev.local.androidreader

import dev.local.androidreader.browser.CosmeticScript
import dev.local.androidreader.browser.RequestKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestKindTest {
  private fun kind(url: String, vararg headers: Pair<String, String>, main: Boolean = false) = RequestKind.of(url, headers.toMap(), main)

  @Test
  fun thePageItselfIsADocument() {
    assertEquals("document", kind("https://comics.example/read/1", "Accept" to "text/html,application/xhtml+xml", main = true))
  }

  @Test
  fun theBrowsersOwnHintWinsWhenPresent() {
    assertEquals("script", kind("https://x.example/a", "sec-fetch-dest" to "script", "Accept" to "*/*"))
    assertEquals("sub_frame", kind("https://x.example/a.js", "Sec-Fetch-Dest" to "iframe"))
    assertEquals("xhr", kind("https://x.example/a.js", "Sec-Fetch-Dest" to "empty"))
    assertEquals("media", kind("https://x.example/a", "Sec-Fetch-Dest" to "video"))
  }

  @Test
  fun otherwiseGoesByWhatThePageAcceptsThenByExtension() {
    assertEquals("stylesheet", kind("https://x.example/theme", "Accept" to "text/css,*/*;q=0.1"))
    assertEquals("image", kind("https://x.example/pixel", "Accept" to "image/avif,image/webp,image/apng,*/*;q=0.8"))
    assertEquals("sub_frame", kind("https://x.example/frame", "Accept" to "text/html,application/xhtml+xml"))
    assertEquals("xhr", kind("https://x.example/api", "Accept" to "application/json, text/plain, */*"))
    assertEquals("script", kind("https://x.example/lib/ads.JS?v=3#x", "Accept" to "*/*"))
    assertEquals("font", kind("https://x.example/f/a.woff2", "Accept" to "*/*", "Origin" to "https://comics.example"))
    assertEquals("media", kind("https://x.example/v/clip.mp4", "Accept" to "*/*"))
    assertEquals("xhr", kind("https://x.example/data.json", "Accept" to "*/*"))
  }

  @Test
  fun anythingGoesIsAScriptUnlessThePagesOwnCodeAskedForIt() {
    assertEquals("script", kind("https://x.example/tag", "Accept" to "*/*"))
    assertEquals("script", kind("https://x.example/tag"))
    assertEquals("xhr", kind("https://x.example/collect", "Accept" to "*/*", "Origin" to "https://comics.example"))
    assertEquals("xhr", kind("https://x.example/collect", "Accept" to "*/*", "X-Requested-With" to "XMLHttpRequest"))
    assertEquals("other", kind("https://x.example/thing", "Accept" to "application/pdf"))
  }

  @Test
  fun namesFromAPageAreUnwrappedAndCapped() {
    // The web view hands back the script's text result quoted a second time.
    val names = CosmeticScript.parseNames("\"{\\\"classes\\\":[\\\"ad-slot\\\",\\\"nav\\\",\\\"\\\"],\\\"ids\\\":[\\\"top\\\"]}\"")!!
    assertEquals(listOf("ad-slot", "nav"), names.classes)
    assertEquals(listOf("top"), names.ids)

    val many = (1..9000).joinToString(",") { "\\\"c$it\\\"" }
    val long = "x".repeat(300)
    val capped = CosmeticScript.parseNames("\"{\\\"classes\\\":[$many],\\\"ids\\\":[\\\"$long\\\",\\\"ok\\\"]}\"")!!
    assertEquals(CosmeticScript.MAX_NAMES, capped.classes.size)
    assertEquals(listOf("ok"), capped.ids)

    for (bad in listOf(null, "", "null", "\"\"", "42", "\"not json\"", "{\"classes\":[]}", "\"{\\\"classes\\\":7,\\\"ids\\\":[]}\"")) assertNull(bad, CosmeticScript.parseNames(bad))
  }

  @Test
  fun selectorsAreHandedToThePageAsDataNotAsCode() {
    val script = CosmeticScript.hide(listOf(".ad-box", "div[data-x=\"a'b\"]", "</script><script>alert(1)//", "x');alert(1);('"))
    // Everything from the lists sits inside one JSON array at the very end of the script.
    val array = script.substringAfterLast("})(").removeSuffix(")")
    assertEquals(listOf(".ad-box", "div[data-x=\"a'b\"]", "</script><script>alert(1)//", "x');alert(1);('"), kotlinx.serialization.json.Json.decodeFromString<List<String>>(array))
    assertFalse(script.substringBeforeLast("})(").contains("alert"))
    assertTrue(script.startsWith("(function(s){"))
  }
}
