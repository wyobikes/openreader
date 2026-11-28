package dev.local.androidreader

import dev.local.androidreader.reader.PageTurns
import org.junit.Assert.assertEquals
import org.junit.Test

class PageTurnsTest {
  @Test
  fun countsPagesEvenWhenAPageIsNotAWholeNumberOfPixels() {
    assertEquals(1, PageTurns.pageCount(0, 1080))
    assertEquals(1, PageTurns.pageCount(1080, 1080))
    assertEquals(28, PageTurns.pageCount(28 * 1080, 1080))
    // 457 CSS pixels at a density of 2.625 is 1199.6 device pixels a page, on a 1200 pixel screen.
    assertEquals(300, PageTurns.pageCount((300 * 1199.625).toInt(), 1200))
    assertEquals(1, PageTurns.pageCount(5000, 0))
  }

  @Test
  fun everyPageHasAnOffsetThatLeadsBackToIt() {
    val range = (300 * 1199.625).toInt()
    val count = PageTurns.pageCount(range, 1200)
    assertEquals(0, PageTurns.offset(0, range, count))
    for (page in 0 until count) assertEquals(page, PageTurns.pageAt(PageTurns.offset(page, range, count), range, count))
    // Out-of-range pages are pulled back to the first and last.
    assertEquals(PageTurns.offset(count - 1, range, count), PageTurns.offset(count + 5, range, count))
    assertEquals(0, PageTurns.offset(-3, range, count))
    // A link's target can leave the row between two pages; the one mostly showing wins.
    assertEquals(10, PageTurns.pageAt(12350, 16 * 1265, 16))
    assertEquals(0, PageTurns.pageAt(100, 0, 1))
  }

  @Test
  fun aSavedPositionFindsTheSamePageAgain() {
    for (count in listOf(1, 2, 7, 28, 333, 5000)) {
      for (page in 0 until count) assertEquals(page, PageTurns.pageFor(PageTurns.fraction(page, count), count))
    }
    // The ends: 0 is the first page and 1 the last, which is how a section is entered backwards.
    assertEquals(0, PageTurns.pageFor(0f, 28))
    assertEquals(27, PageTurns.pageFor(1f, 28))
    assertEquals(0, PageTurns.pageFor(1f, 1))
    // A position saved by the scrolling reader (a share of the way down) lands in proportion.
    assertEquals(14, PageTurns.pageFor(0.5f, 28))
    assertEquals(0f, PageTurns.fraction(0, 1))
  }

  @Test
  fun lettingGoTurnsThePageOnlyAfterARealDragOrAFlick() {
    val width = 1080
    val flick = 400f
    assertEquals(0, PageTurns.settle(dragged = -100f, velocity = -50f, width = width, flickVelocity = flick))
    assertEquals(1, PageTurns.settle(dragged = -300f, velocity = 0f, width = width, flickVelocity = flick))
    assertEquals(-1, PageTurns.settle(dragged = 300f, velocity = 0f, width = width, flickVelocity = flick))
    // A quick flick turns the page however short it was.
    assertEquals(1, PageTurns.settle(dragged = -40f, velocity = -900f, width = width, flickVelocity = flick))
    assertEquals(-1, PageTurns.settle(dragged = 40f, velocity = 900f, width = width, flickVelocity = flick))
    // Dragged one way then flicked back: the flick is what the reader meant.
    assertEquals(-1, PageTurns.settle(dragged = -500f, velocity = 900f, width = width, flickVelocity = flick))
  }
}
