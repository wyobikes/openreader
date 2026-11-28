package dev.local.androidreader.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.webkit.WebView
import dev.local.androidreader.reader.PageTurns
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A web view that shows a book section one page at a time.
 *
 * The section's own layout (see `BookHtml.css`) sets it out as a row of screen-wide pages. This
 * view never lets that row be scrolled freely: a swipe drags the current page and letting go
 * settles on a whole page, a tap on either side turns one page, and so do the arrow and page
 * keys and a mouse wheel. Everything is done from this side, so the book needs no script.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
internal class PagedWebView(context: Context) : WebView(context) {
  /** Called with the page now showing (from 0) and how many the section has. */
  var onPage: (page: Int, count: Int) -> Unit = { _, _ -> }
  var onCentreTap: () -> Unit = {}

  /** Called when the reader tries to go past the last or before the first page of the section. */
  var onPastEnd: () -> Unit = {}
  var onPastStart: () -> Unit = {}

  private val configuration = ViewConfiguration.get(context)
  private val touchSlop = configuration.scaledTouchSlop
  private val flickVelocity = configuration.scaledMinimumFlingVelocity * 4f

  /** The page being shown, or the one being moved to. */
  private var page = 0
  private var animator: ValueAnimator? = null
  private var velocity: VelocityTracker? = null
  private var downX = 0f
  private var downY = 0f
  private var downTime = 0L
  private var dragFrom = 0
  private var dragging = false

  init {
    isHorizontalScrollBarEnabled = false
    isVerticalScrollBarEnabled = false
    overScrollMode = View.OVER_SCROLL_NEVER
  }

  private val range: Int
    get() = computeHorizontalScrollRange()

  val pageCount: Int
    get() = PageTurns.pageCount(range, width)

  /** The reading position within the section, 0 to 1. */
  val fraction: Float
    get() = PageTurns.fraction(page, pageCount)

  /** Runs [action] once the text has been laid out, which is when page positions are known. */
  fun whenLaidOut(action: () -> Unit) =
    postVisualStateCallback(
      0,
      object : WebView.VisualStateCallback() {
        override fun onComplete(requestId: Long) = action()
      },
    )

  /**
   * Shows the page a saved position falls on. A position of 0 keeps whatever page the view is
   * already on, which is page one unless the section was opened at a link's target.
   */
  fun land(position: Float) {
    val count = pageCount
    show(if (position <= 0f) PageTurns.pageAt(scrollX, range, count) else PageTurns.pageFor(position, count), animate = false)
    alpha = 1f
  }

  /** Makes a change that re-flows the text (such as a new text size) and stays at the same place in it. */
  fun keepingPlace(change: () -> Unit) {
    val position = fraction
    change()
    whenLaidOut { show(PageTurns.pageFor(position, pageCount), animate = false) }
  }

  /** Moves by [delta] pages, or reports that the section has no more pages that way. */
  fun turn(delta: Int) {
    val target = page + delta
    when {
      target < 0 -> onPastStart()
      target >= pageCount -> onPastEnd()
      else -> show(target, animate = true)
    }
  }

  private fun show(target: Int, animate: Boolean) {
    val count = pageCount
    page = target.coerceIn(0, count - 1)
    val to = PageTurns.offset(page, range, count)
    animator?.cancel()
    if (animate && to != scrollX) {
      animator =
        ValueAnimator.ofInt(scrollX, to).apply {
          duration = 220
          interpolator = DecelerateInterpolator()
          addUpdateListener { scrollTo(it.animatedValue as Int, 0) }
          start()
        }
    } else {
      scrollTo(to, 0)
    }
    onPage(page, count)
  }

  override fun onTouchEvent(event: MotionEvent): Boolean {
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        animator?.end()
        downX = event.x
        downY = event.y
        downTime = event.eventTime
        dragFrom = scrollX
        dragging = false
        velocity?.recycle()
        velocity = VelocityTracker.obtain().also { it.addMovement(event) }
        super.onTouchEvent(event)
      }
      MotionEvent.ACTION_MOVE -> {
        velocity?.addMovement(event)
        val dx = event.x - downX
        if (!dragging && (abs(dx) > touchSlop || abs(event.y - downY) > touchSlop)) {
          dragging = true
          // From here on the gesture is a page turn, so the page itself must not also treat it
          // as a tap on a link or as scrolling of its own.
          val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
          super.onTouchEvent(cancel)
          cancel.recycle()
        }
        // The page follows the finger. Movements are never passed on, so the row cannot be
        // scrolled to anywhere except where this view puts it.
        if (dragging) scrollTo((dragFrom - dx).roundToInt().coerceIn(0, (range - width).coerceAtLeast(0)), 0)
      }
      MotionEvent.ACTION_UP -> {
        if (dragging) {
          velocity?.addMovement(event)
          velocity?.computeCurrentVelocity(1000)
          val delta = PageTurns.settle(event.x - downX, velocity?.xVelocity ?: 0f, width, flickVelocity)
          // At either end of the section the page cannot follow the finger; fall back, then move on.
          if (delta == 0 || page + delta !in 0 until pageCount) show(page, animate = true)
          if (delta != 0) turn(delta)
        } else {
          super.onTouchEvent(event)
          // A press held long enough to select text is not a tap.
          if (event.eventTime - downTime < ViewConfiguration.getLongPressTimeout()) tapped(event.x)
        }
        endGesture()
      }
      MotionEvent.ACTION_CANCEL -> {
        if (dragging) show(page, animate = true) else super.onTouchEvent(event)
        endGesture()
      }
      else -> if (!dragging) super.onTouchEvent(event)
    }
    return true
  }

  private fun endGesture() {
    dragging = false
    velocity?.recycle()
    velocity = null
  }

  /** Tap zones: the sides turn the page, the middle shows or hides the controls. */
  private fun tapped(x: Float) {
    // A tap on a link belongs to the link.
    val hit = hitTestResult.type
    if (hit == WebView.HitTestResult.SRC_ANCHOR_TYPE || hit == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) return
    val across = x / width.coerceAtLeast(1)
    when {
      across > 0.7f -> turn(1)
      across < 0.3f -> turn(-1)
      else -> onCentreTap()
    }
  }

  override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
    when (keyCode) {
      KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE -> true.also { turn(1) }
      KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_PAGE_UP -> true.also { turn(-1) }
      KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> true
      else -> super.onKeyDown(keyCode, event)
    }

  /** A mouse wheel or trackpad turns pages instead of sliding the row part of the way. */
  override fun onGenericMotionEvent(event: MotionEvent): Boolean {
    if (event.isFromSource(InputDevice.SOURCE_CLASS_POINTER) && event.actionMasked == MotionEvent.ACTION_SCROLL) {
      val amount = event.getAxisValue(MotionEvent.AXIS_VSCROLL) - event.getAxisValue(MotionEvent.AXIS_HSCROLL)
      if (animator?.isRunning != true && amount != 0f) turn(if (amount < 0) 1 else -1)
      return true
    }
    return super.onGenericMotionEvent(event)
  }

  private val realign = Runnable {
    if (!dragging && animator?.isRunning != true) show(PageTurns.pageAt(scrollX, range, pageCount), animate = false)
  }

  /**
   * The page moves on its own in one case: following a link to a place inside the section, which
   * can leave it between two pages. Once it settles, line it up on the page it mostly shows.
   */
  override fun onScrollChanged(left: Int, top: Int, oldLeft: Int, oldTop: Int) {
    super.onScrollChanged(left, top, oldLeft, oldTop)
    removeCallbacks(realign)
    if (!dragging && animator?.isRunning != true && left != PageTurns.offset(page, range, pageCount)) postDelayed(realign, 120)
  }

  /** A new screen size (rotation, split screen) re-flows the text; stay at the same place in it. */
  override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
    super.onSizeChanged(width, height, oldWidth, oldHeight)
    if (oldWidth > 0 && (width != oldWidth || height != oldHeight)) {
      val position = PageTurns.fraction(page, PageTurns.pageCount(range, oldWidth))
      whenLaidOut { show(PageTurns.pageFor(position, pageCount), animate = false) }
    }
  }

  override fun onDetachedFromWindow() {
    animator?.cancel()
    removeCallbacks(realign)
    super.onDetachedFromWindow()
  }
}
