package dev.local.androidreader.browser

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Message
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import dev.local.androidreader.ReaderApp
import dev.local.androidreader.download.DownloadHeaders
import dev.local.androidreader.download.Downloader
import dev.local.androidreader.ui.denyLocalAccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayInputStream
import java.io.File

const val ENGINE_LABEL = "WebView · Brave ad-block engine"

/** How long after a tap a navigation still counts as the result of that tap. */
private const val TAP_WINDOW_MS = 3_000L

/** How long the very first page waits for the ad lists to arrive when none are saved yet. */
private const val FIRST_DOWNLOAD_WAIT_MS = 8_000L

/** How long after a page finishes loading its late-arriving ads are looked for once more. */
private const val SECOND_PASS_MS = 2_500L

private var sharedBlocklist: BlocklistStore? = null
private var sharedFilters: FilterListStore? = null
private var sharedGuard: NavigationGuard? = null
private var serviceWorkersFiltered = false

private fun blocklist(app: ReaderApp): BlocklistStore =
  sharedBlocklist ?: BlocklistStore(File(app.filesDir, "adblock"), app.httpClient).also { sharedBlocklist = it }

private fun filters(app: ReaderApp): FilterListStore =
  sharedFilters ?: FilterListStore(File(app.filesDir, "adblock"), app.httpClient).also { sharedFilters = it }

/** One guard for the whole run of the app, so a site opened anyway stays trusted across tab switches. */
private fun guard(blocklist: BlocklistStore): NavigationGuard =
  sharedGuard ?: NavigationGuard(blocklist::isBlocked).also { sharedGuard = it }

private fun emptyResponse() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

/**
 * A page's service worker fetches on the page's behalf, and those requests do not pass through
 * the page's own request filter. This puts the same ad list in front of them.
 */
private fun filterServiceWorkers(blocklist: BlocklistStore) {
  if (serviceWorkersFiltered) return
  serviceWorkersFiltered = true
  ServiceWorkerController.getInstance()
    .setServiceWorkerClient(
      object : ServiceWorkerClient() {
        override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
          val host = request.url.host ?: return null
          return if (blocklist.isBlocked(host)) emptyResponse() else null
        }
      }
    )
}

private fun noteFor(blocklist: BlocklistStore, filters: FilterListStore): String? =
  when {
    blocklist.size == 0 && filters.engine == null -> "Ad blocking is off: the ad lists have not been downloaded yet"
    !AdEngine.available -> "$ENGINE_LABEL is not available on this device; using domain lists only"
    else -> null
  }

/**
 * The system WebView with ads taken out: requests are checked against the filter lists by Brave's
 * engine and against the domain lists, the elements the lists name are hidden, pop-up windows are
 * refused, and the page is stopped from leaving for another site unless the reader tapped a link.
 */
@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
fun BrowserEngineView(state: BrowserState, onDownload: (DownloadRequest) -> Unit, modifier: Modifier = Modifier) {
  val app = LocalContext.current.applicationContext as ReaderApp
  val blocklist = remember { blocklist(app) }
  val filters = remember { filters(app) }
  val guard = remember { guard(blocklist) }
  val scope = rememberCoroutineScope()
  val currentOnDownload by rememberUpdatedState(onDownload)
  // No page is loaded until the ad lists are in memory, so the first page is filtered like any other.
  var ready by remember { mutableStateOf(false) }
  LaunchedEffect(Unit) {
    blocklist.load()
    // A saved engine reads back quickly; building one from scratch does not hold the page up.
    filters.load()
    filterServiceWorkers(blocklist)
    val update = launch { blocklist.refresh() }
    // With nothing saved yet (the first run), give the download a moment before going ahead without it.
    if (blocklist.size == 0) withTimeoutOrNull(FIRST_DOWNLOAD_WAIT_MS) { update.join() }
    state.blockerNote = noteFor(blocklist, filters)
    ready = true
    update.join()
    filters.refresh()
    state.blockerNote = noteFor(blocklist, filters)
  }

  AndroidView(
    modifier = modifier,
    factory = { context ->
      WebView(context).apply {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        // Web pages get no access to files or other apps' data on the phone.
        settings.denyLocalAccess()
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        // Ask us before opening a window, so pop-ups can be refused in onCreateWindow.
        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = false
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)

        // Read on WebView's network threads, written on the main thread.
        var pageHost: String? = null
        var pageUrl: String? = null

        /**
         * Hides what the lists say to hide on this page: first the rules written for this site,
         * then the general rules that match the class and id names the page actually uses.
         */
        fun hideAds(view: WebView, url: String, includeGeneral: Boolean) {
          val engine = filters.engine ?: return
          if (!url.startsWith("http")) return
          val found = engine.cosmetics(url) ?: return
          if (found.hide.isNotEmpty()) view.evaluateJavascript(CosmeticScript.hide(found.hide), null)
          if (!includeGeneral || found.genericHide) return
          view.evaluateJavascript(CosmeticScript.collectNames) { result ->
            val names = CosmeticScript.parseNames(result) ?: return@evaluateJavascript
            scope.launch {
              val selectors = withContext(Dispatchers.Default) { engine.genericSelectors(names.classes, names.ids, found.exceptions) }
              // Only if the reader is still on that page.
              if (selectors.isNotEmpty() && pageUrl == url) view.evaluateJavascript(CosmeticScript.hide(selectors), null)
            }
          }
        }
        state.blocked = 0
        state.held = null
        state.loading = true

        // Only watched, never consumed: when the reader last lifted a finger from the page.
        var lastTapAt = 0L
        setOnTouchListener { _, event ->
          if (event.actionMasked == MotionEvent.ACTION_UP) lastTapAt = SystemClock.uptimeMillis()
          false
        }

        webViewClient =
          object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
              val host = request.url.host ?: return null
              // The page itself is never blocked; the reader chose to go there.
              if (request.isForMainFrame) return null
              val url = request.url.toString()
              val verdict =
                filters.engine?.check(url, pageUrl ?: url, RequestKind.of(url, request.requestHeaders.orEmpty(), isMainFrame = false))
                  ?: AdEngine.Verdict.NO_MATCH
              val blocked =
                when (verdict) {
                  AdEngine.Verdict.BLOCK -> true
                  // The filter lists say this one is needed for the page to work.
                  AdEngine.Verdict.EXCEPTION -> false
                  // The domain lists never block the page's own host.
                  AdEngine.Verdict.NO_MATCH -> host != pageHost && blocklist.isBlocked(host)
                }
              if (!blocked) return null
              view.post { state.blocked = (state.blocked ?: 0) + 1 }
              return emptyResponse()
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
              val scheme = request.url.scheme
              // Refuse links that would leave the browser (app stores, intents, dialers).
              if (scheme != "http" && scheme != "https") return true
              val host = request.url.host ?: return false
              if (!request.isForMainFrame) return false
              // Leaving this site is allowed when the reader has just tapped a link. A jump the
              // page makes by itself, or to a listed ad host, is held for the reader to decide.
              val hit = view.hitTestResult.type
              val onLink = hit == WebView.HitTestResult.SRC_ANCHOR_TYPE || hit == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
              val tappedLink = onLink && SystemClock.uptimeMillis() - lastTapAt < TAP_WINDOW_MS
              val verdict = guard.check(pageHost, host, request.isRedirect, tappedLink)
              if (verdict == NavigationGuard.Verdict.ALLOW) return false
              state.blocked = (state.blocked ?: 0) + 1
              state.held = HeldNavigation(request.url.toString(), host, onAdList = verdict == NavigationGuard.Verdict.HOLD_LISTED)
              return true
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
              pageHost = runCatching { url.toUri().host }.getOrNull()
              pageUrl = url
              state.url = url
              state.loading = true
              state.blocked = 0
              state.held = null
            }

            override fun onPageFinished(view: WebView, url: String) {
              state.loading = false
              state.title = view.title.orEmpty()
              hideAds(view, url, includeGeneral = true)
              // Many ads are added to a page after it has loaded.
              view.postDelayed({ if (pageUrl == url) hideAds(view, url, includeGeneral = true) }, SECOND_PASS_MS)
            }

            // Called as soon as the new page replaces the old one, before most of it has arrived.
            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
              pageHost = runCatching { url.toUri().host }.getOrNull()
              pageUrl = url
              hideAds(view, url, includeGeneral = false)
              state.url = url
              state.canGoBack = view.canGoBack()
              state.canGoForward = view.canGoForward()
            }
          }

        webChromeClient =
          object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
              state.progress = newProgress
            }

            // Returning false refuses every new window, which is how pop-ups and pop-unders arrive.
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean = false
          }

        setDownloadListener { rawUrl, userAgent, contentDisposition, _, _ ->
          // The address comes from the page, so it is parsed strictly here, and the parsed form
          // is the only one used from this point on.
          val url = rawUrl.toHttpUrlOrNull()?.toString()
          if (url == null) {
            Toast.makeText(context, "This kind of download is not supported", Toast.LENGTH_LONG).show()
            return@setDownloadListener
          }
          val headers =
            buildMap {
              userAgent?.let { put("User-Agent", it) }
              // Cookies for this address only; they are dropped if the download is redirected elsewhere.
              CookieManager.getInstance().getCookie(url)?.let { put("Cookie", it) }
              DownloadHeaders.referer(state.url, url)?.let { put("Referer", it) }
            }
          currentOnDownload(DownloadRequest(url, Downloader.fileNameFromContentDisposition(contentDisposition), headers))
        }

        val webView = this
        state.controls =
          object : BrowserControls {
            override fun load(url: String) {
              guard.startedByReader()
              webView.loadUrl(url)
            }

            override fun back() {
              guard.startedByReader()
              webView.goBack()
            }

            override fun forward() {
              guard.startedByReader()
              webView.goForward()
            }

            override fun reload() {
              guard.startedByReader()
              webView.reload()
            }

            override fun stop() = webView.stopLoading()

            override fun openAnyway(url: String) {
              url.toUri().host?.let(guard::allow)
              webView.loadUrl(url)
            }
          }
      }
    },
    update = { webView ->
      // The first page waits for the ad lists; the tag records that it has been asked for.
      if (ready && webView.tag == null) {
        webView.tag = true
        guard.startedByReader()
        webView.loadUrl(state.url)
      }
    },
    onRelease = { webView ->
      state.controls = null
      state.canGoBack = false
      state.canGoForward = false
      webView.stopLoading()
      webView.destroy()
    },
  )
}
