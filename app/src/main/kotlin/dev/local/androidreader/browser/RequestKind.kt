package dev.local.androidreader.browser

/**
 * Works out what kind of thing a web page is asking for, in the vocabulary filter lists use
 * (`script`, `image`, `stylesheet`…). Many rules only apply to one kind.
 *
 * The web view does not say, so this goes by what the request itself shows: the browser's own
 * hint where there is one, then what the page says it will accept, then the file extension.
 * No Android dependencies.
 */
object RequestKind {
  private val BY_DESTINATION =
    mapOf(
      "script" to "script", "worker" to "script", "sharedworker" to "script", "serviceworker" to "script",
      "style" to "stylesheet", "image" to "image", "font" to "font",
      "iframe" to "sub_frame", "frame" to "sub_frame", "document" to "sub_frame",
      "audio" to "media", "video" to "media", "track" to "media",
      "object" to "object", "embed" to "object", "empty" to "xhr",
    )

  private val BY_EXTENSION =
    listOf(
        "script" to "js mjs",
        "stylesheet" to "css",
        "image" to "png jpg jpeg gif webp avif svg ico bmp",
        "font" to "woff woff2 ttf otf eot",
        "media" to "mp4 webm m3u8 m4s ts mp3 ogg m4a aac mpd mov",
        "xhr" to "json xml",
      )
      .flatMap { (kind, extensions) -> extensions.split(' ').map { it to kind } }
      .toMap()

  /** [headers] are the request's headers; their names are matched without regard to case. */
  fun of(url: String, headers: Map<String, String>, isMainFrame: Boolean): String {
    if (isMainFrame) return "document"
    fun header(name: String) = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.trim()?.lowercase()

    header("Sec-Fetch-Dest")?.let { destination -> BY_DESTINATION[destination]?.let { return it } }

    val accept = header("Accept").orEmpty()
    when {
      accept.startsWith("text/css") -> return "stylesheet"
      accept.startsWith("image/") -> return "image"
      accept.startsWith("text/html") -> return "sub_frame"
      accept.startsWith("application/json") -> return "xhr"
    }

    val path = url.substringBefore('#').substringBefore('?')
    val extension = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()
    BY_EXTENSION[extension]?.let { return it }

    // Left with "accepts anything": a request made by the page's own code names itself or says
    // where it comes from; a plain script tag does neither.
    if (header("X-Requested-With") != null || header("Origin") != null) return "xhr"
    return if (accept == "*/*" || accept.isEmpty()) "script" else "other"
  }
}
