package dev.local.androidreader

import dev.local.androidreader.browser.NavigationGuard
import dev.local.androidreader.browser.NavigationGuard.Verdict.ALLOW
import dev.local.androidreader.browser.NavigationGuard.Verdict.HOLD_LISTED
import dev.local.androidreader.browser.NavigationGuard.Verdict.HOLD_UNASKED
import org.junit.Assert.assertEquals
import org.junit.Test

class NavigationGuardTest {
  private fun guard() = NavigationGuard { host -> host.endsWith("ads.example") }

  @Test
  fun hostsAreGroupedIntoSites() {
    val site = NavigationGuard::siteOf
    assertEquals("example.com", site("www.example.com"))
    assertEquals("example.com", site("a.b.cdn.Example.COM."))
    assertEquals("example.co.uk", site("shop.example.co.uk"))
    assertEquals("example.com.au", site("example.com.au"))
    assertEquals("example.com", site("example.com"))
    assertEquals("localhost", site("localhost"))
    assertEquals("192.168.1.20", site("192.168.1.20"))
  }

  @Test
  fun movingWithinASiteIsAlwaysAllowed() {
    val guard = guard()
    assertEquals(ALLOW, guard.check("www.comics.example", "cdn.comics.example", isRedirect = false, tappedLink = false))
    assertEquals(ALLOW, guard.check("www.comics.example", "www.comics.example", isRedirect = false, tappedLink = true))
  }

  @Test
  fun leavingASiteNeedsATapOnALink() {
    val guard = guard()
    // The reader tapped a link to a file host, which then redirects twice more.
    assertEquals(ALLOW, guard.check("comics.example", "go.shortener.example", isRedirect = false, tappedLink = true))
    assertEquals(ALLOW, guard.check("go.shortener.example", "files.example", isRedirect = true, tappedLink = false))
    assertEquals(ALLOW, guard.check("go.shortener.example", "dl7.files.example", isRedirect = true, tappedLink = false))
    // The page sends the tab somewhere by itself: a timer, or a tap that was not on a link.
    assertEquals(HOLD_UNASKED, guard.check("comics.example", "win-a-phone.example", isRedirect = false, tappedLink = false))
  }

  @Test
  fun aSameSiteHopCannotBeUsedToSmuggleARedirectOut() {
    val guard = guard()
    // The page goes to its own /out address (allowed), which the server redirects to an advertiser.
    assertEquals(ALLOW, guard.check("comics.example", "comics.example", isRedirect = false, tappedLink = false))
    assertEquals(HOLD_UNASKED, guard.check("comics.example", "win-a-phone.example", isRedirect = true, tappedLink = false))
  }

  @Test
  fun aListedDestinationIsHeldEvenWhenALinkWasTapped() {
    val guard = guard()
    assertEquals(HOLD_LISTED, guard.check("comics.example", "click.ads.example", isRedirect = false, tappedLink = true))
    assertEquals(HOLD_LISTED, guard.check("comics.example", "click.ads.example", isRedirect = true, tappedLink = false))
  }

  @Test
  fun whatTheReaderStartsIsTrustedThroughItsRedirects() {
    val guard = guard()
    guard.check("comics.example", "comics.example", isRedirect = false, tappedLink = false)
    // Typing an address: the page itself is not asked about, and its redirects may cross sites.
    guard.startedByReader()
    assertEquals(ALLOW, guard.check("comics.example", "www.other.example", isRedirect = true, tappedLink = false))
    // The very first page has nothing before it.
    assertEquals(ALLOW, guard().check(null, "start.example", isRedirect = false, tappedLink = false))
  }

  @Test
  fun openAnywayTrustsThatSiteFromThenOn() {
    val guard = guard()
    assertEquals(HOLD_UNASKED, guard.check("comics.example", "dl.files.example", isRedirect = false, tappedLink = false))
    guard.allow("dl.files.example")
    assertEquals(ALLOW, guard.check("comics.example", "dl.files.example", isRedirect = false, tappedLink = false))
    assertEquals(ALLOW, guard.check("comics.example", "other.files.example", isRedirect = false, tappedLink = false))
    // Including a listed site the reader insisted on, but nothing else.
    assertEquals(HOLD_LISTED, guard.check("comics.example", "click.ads.example", isRedirect = false, tappedLink = false))
    guard.allow("click.ads.example")
    assertEquals(ALLOW, guard.check("comics.example", "click.ads.example", isRedirect = false, tappedLink = false))
    assertEquals(HOLD_UNASKED, guard.check("comics.example", "win-a-phone.example", isRedirect = false, tappedLink = false))
  }
}
