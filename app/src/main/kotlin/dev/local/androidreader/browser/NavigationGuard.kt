package dev.local.androidreader.browser

/**
 * Decides whether a page may take the browser to a different site.
 *
 * Ad-funded pages often do this uninvited: a tap anywhere on the page, or a timer, sends the
 * whole tab to an advertiser. The rule here is that leaving a site needs the reader to have
 * tapped an actual link. Anything else is held, and the reader is shown where the page wanted to
 * go and can open it anyway. No Android dependencies.
 */
class NavigationGuard(private val isListed: (host: String) -> Boolean) {
  enum class Verdict {
    ALLOW,

    /** The destination is on the ad list. */
    HOLD_LISTED,

    /** The page tried to leave its site without the reader tapping a link. */
    HOLD_UNASKED,
  }

  /** Sites the reader chose to open anyway; trusted until the app is closed. */
  private val allowed = HashSet<String>()

  /** Whether the navigation now in progress, including its redirects, was started by the reader. */
  private var chainTrusted = true

  /** The reader typed an address, went back or forward, or reloaded. */
  fun startedByReader() {
    chainTrusted = true
  }

  /** The reader chose "Open anyway" for [host]. */
  fun allow(host: String) {
    allowed += siteOf(host)
    chainTrusted = true
  }

  /**
   * Judges a main-frame navigation from the page on [pageHost] to [targetHost]. [isRedirect]
   * marks a step the server added to a navigation already judged; [tappedLink] says the reader
   * had just tapped a link when a new navigation began.
   */
  fun check(pageHost: String?, targetHost: String, isRedirect: Boolean, tappedLink: Boolean): Verdict {
    // A redirect inherits the standing of the navigation it belongs to.
    if (!isRedirect) chainTrusted = tappedLink
    val target = siteOf(targetHost)
    if (target in allowed || (pageHost != null && siteOf(pageHost) == target)) return Verdict.ALLOW
    if (isListed(targetHost)) return Verdict.HOLD_LISTED
    return if (chainTrusted || pageHost == null) Verdict.ALLOW else Verdict.HOLD_UNASKED
  }

  companion object {
    /** Second-level labels that are part of the suffix in many countries, as in `example.co.uk`. */
    private val SUFFIX_LABELS = setOf("co", "com", "org", "net", "gov", "edu", "ac", "or", "ne", "go")

    /**
     * The site a host belongs to: `cdn.example.com` and `www.example.com` are both `example.com`.
     * This is an approximation that needs no list of public suffixes. Where it errs it nearly
     * always treats two hosts as one site, which only makes the guard more permissive.
     */
    fun siteOf(host: String): String {
      val labels = host.lowercase().trimEnd('.').split('.')
      // An IP address is its own site.
      if (labels.size <= 2 || labels.all { label -> label.all(Char::isDigit) }) return labels.joinToString(".")
      val countrySuffix = labels.last().length == 2 && labels[labels.size - 2] in SUFFIX_LABELS
      return labels.takeLast(if (countrySuffix) 3 else 2).joinToString(".")
    }
  }
}
