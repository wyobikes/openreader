package dev.local.androidreader.epub

import java.net.URLDecoder

/** Helpers for showing a book's chapters in a web view. No Android dependencies. */
object BookHtml {
  /** A made-up address the book's files are served from; `.invalid` can never be a real site. */
  const val ORIGIN = "https://book.invalid/"

  /** The address of a file inside the book. */
  fun url(path: String): String =
    ORIGIN + path.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

  /** The file inside the book that an address refers to, or null for any other address. */
  fun path(url: String): String? {
    if (!url.startsWith(ORIGIN)) return null
    val raw = url.removePrefix(ORIGIN).substringBefore('#').substringBefore('?')
    // Decode once only: a file name may itself contain "#" or "%".
    return runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrNull()?.let(EpubBook::normalize)
  }

  /**
   * Reading styles laid over the book's own. The section is poured into columns exactly one
   * screen wide and one screen tall, set side by side, so the reader can move across it a whole
   * page at a time; this is done by layout alone, with no script. On top of that: comfortable
   * margins and line length, pictures that fit a page, and for dark mode, light text on a dark
   * page whatever the book specifies.
   */
  fun css(dark: Boolean, topInset: Int = 0, bottomInset: Int = 0): String {
    // A page fills the whole screen in full-screen reading, so the text itself keeps clear of
    // the camera cutout at the top and the gesture area and page number at the bottom. All
    // lengths are CSS pixels, so the page size does not depend on the book's own font sizes.
    val top = 16 + topInset.coerceAtLeast(0)
    val bottom = 40 + bottomInset.coerceAtLeast(0)
    val base =
      "html{-webkit-text-size-adjust:100%;box-sizing:border-box!important;width:auto!important;height:100vh!important;" +
        "margin:0!important;padding:${top}px 0 ${bottom}px!important;" +
        "column-width:100vw!important;column-gap:0!important;column-fill:auto!important}" +
        // The side margins are on the body so that they repeat on every page; on a wide screen
        // they grow to keep lines a readable length.
        "body{margin:0!important;padding:0 max(20px,calc(50vw - 340px))!important;width:auto!important;max-width:none!important;" +
        "height:auto!important;min-height:0!important;position:static!important;overflow:visible!important;columns:auto!important;" +
        "line-height:1.55;overflow-wrap:break-word}" +
        "img,svg,video{max-width:100%!important;max-height:calc(100vh - ${top + bottom}px)!important;height:auto!important;break-inside:avoid}" +
        "h1,h2,h3,h4,h5,h6{break-after:avoid}" +
        "pre{white-space:pre-wrap}"
    return if (dark) {
      base +
        "html,body{background:#121212!important}" +
        "body,body *{color:#e3e3e3!important;background-color:transparent!important;border-color:#555!important}" +
        "a,a *{color:#8ab4f8!important}"
    } else {
      base + "html,body{background:#ffffff}body{color:#1b1b1b}"
    }
  }

  /** Adds a style block to a chapter, inside its head when it has one. */
  fun inject(document: String, css: String): String {
    val style = "<style>$css</style>"
    val headEnd = Regex("</head\\s*>", RegexOption.IGNORE_CASE).find(document)
    if (headEnd != null) return document.substring(0, headEnd.range.first) + style + document.substring(headEnd.range.first)
    val bodyStart = Regex("<body[^>]*>", RegexOption.IGNORE_CASE).find(document)
    if (bodyStart != null) return document.substring(0, bodyStart.range.last + 1) + style + document.substring(bodyStart.range.last + 1)
    return style + document
  }

  fun isChapterType(mediaType: String): Boolean = mediaType == "application/xhtml+xml" || mediaType == "text/html"
}
