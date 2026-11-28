package dev.local.androidreader.reader

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The arithmetic behind turning pages in a book section that is laid out as a row of screen-wide
 * pages. Kept free of UI types so it can be tested.
 *
 * [range] is the full width of the row and [width] the width of the screen, both in pixels.
 */
object PageTurns {
  /** How far a page must be dragged, as a share of its width, for letting go to turn it. */
  const val DRAG_TO_TURN = 0.2f

  /** How many pages the row holds. A page is not always a whole number of pixels wide. */
  fun pageCount(range: Int, width: Int): Int = if (width <= 0 || range <= width) 1 else (range.toFloat() / width).roundToInt().coerceAtLeast(1)

  /** Where the row must be scrolled to for [page] to fill the screen. */
  fun offset(page: Int, range: Int, count: Int): Int = (page.coerceIn(0, count - 1).toLong() * range / count).toInt()

  /** The page that fills most of the screen when the row is scrolled to [scrollX]. */
  fun pageAt(scrollX: Int, range: Int, count: Int): Int =
    if (range <= 0) 0 else (scrollX.toDouble() * count / range).roundToInt().coerceIn(0, count - 1)

  /**
   * The reading position as a share of the section, 0 to 1. The middle of the page is used, so
   * the same page is found again whatever rounding the number goes through.
   */
  fun fraction(page: Int, count: Int): Float = if (count <= 1) 0f else (page + 0.5f) / count

  /** The page a saved position falls on. 0 is the first page and 1 the last. */
  fun pageFor(fraction: Float, count: Int): Int = (fraction.coerceIn(0f, 1f) * count).toInt().coerceIn(0, (count - 1).coerceAtLeast(0))

  /**
   * What letting go of a dragged page does: +1 for the next page, -1 for the previous one, 0 to
   * fall back. [dragged] is how far the finger moved (negative is leftwards, towards the next
   * page) and [velocity] how fast it was moving when lifted, in pixels per second. A quick flick
   * decides it even when short; otherwise the page must have been dragged far enough.
   */
  fun settle(dragged: Float, velocity: Float, width: Int, flickVelocity: Float): Int =
    when {
      abs(velocity) >= flickVelocity -> if (velocity < 0) 1 else -1
      abs(dragged) >= width * DRAG_TO_TURN -> if (dragged < 0) 1 else -1
      else -> 0
    }
}
