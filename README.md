# Open Reader

**An open source comic and book reader for Android that also finds and fetches what you read.**

Open Reader reads comics (CBZ, CBR) and books (EPUB, PDF), connects to your own library servers,
and has a built-in browser and downloader, so finding something, downloading it and reading it all
happen in one app. No accounts, no ads, no tracking.

## What it does

- **Reads comics.** CBZ and CBR, full screen, with pinch and double-tap zoom, tap-to-turn, and
  right-to-left mode for manga.
- **Reads books.** EPUB as flowing text, with adjustable text size, a contents list, and light
  and dark pages. PDFs open page by page.
- **Keeps a tidy library.** Everything you add lands on one of two shelves, **Comics** or
  **Books**, and each item remembers where you stopped.
- **Connects to your servers.**
  - **Komga** has built-in support: browse, search, download, or read online page by page
    without downloading.
  - **OPDS** covers most other libraries: Calibre-Web, Calibre-Web-Automated, Kavita and
    anything else that offers an OPDS catalogue.
  - The **Internet Archive** is included as a source of openly licensed comics.
- **Browses and downloads.** A built-in web browser with ad blocking hands any download
  straight to the built-in downloader, which queues it, resumes it if interrupted, and files it
  in the library.
- **Converts PDFs to EPUB**, so text-based PDFs reflow to fit your screen.
- **Looks after your eyes.** Follow the system theme, or choose light or dark.

## What it runs on

Android 7 or later. **The main build is 64-bit only**, which covers nearly every phone and
tablet sold in the last several years. Older devices with a 32-bit processor need the separate
32-bit build; see [Building it yourself](#building-it-yourself).

## How the library is organised

Files are sorted by type when they arrive:

| File type | Shelf |
|---|---|
| `.cbz`, `.cbr` | Comics |
| `.epub`, `.pdf` | Books |

CBR files are kept as they are and read directly; only the rare "solid" CBR, whose pages cannot
be reached out of order, is converted to CBZ on the way in. A CBR page whose data has been
altered is shown as it is, not refused: the checksum of an uncompressed page is not verified. A zip that bundles several comics or
books is unpacked into its parts. Files are recognised by their contents, so a wrong or missing file
extension does not matter.

If something lands on the wrong shelf (a comic saved as a PDF, say), **press and hold it and
choose "Move to Comics" or "Move to Books"**. The move is remembered.

## Converting PDF to EPUB

There are two ways:

- **One at a time:** press and hold a PDF in the library and choose **Convert to EPUB**.
- **Automatically:** turn on **Convert PDFs to EPUB** in the Downloads tab, and every PDF you
  download gets an EPUB copy.

The original PDF is always kept. Only the text is carried over; pictures, tables and page layout
are not.

> **Scanned PDFs cannot be converted.** A scan is a set of pictures of pages with no text behind
> them, so there is nothing to convert. Open Reader will tell you when that is the case.

## The built-in browser

There is nothing special about it, and that is deliberate. It does two things well:

- **Blocks ads.** Every request a page makes is checked against the same filter lists uBlock
  Origin uses by default (EasyList, EasyPrivacy and uBlock's own), by Brave's ad-block engine,
  and against large lists of advertising domains. The parts of a page those lists name are
  hidden, and pop-up windows are refused.
- **Keeps you on the page you chose.** A page cannot send you to another site unless you tapped
  a link. When one tries, the browser shows where it wanted to go, with **Open anyway** if you
  did mean to go there.
- **One-tap downloads.** Tap a download link and the file goes to the downloader, then into the
  right shelf of your library. No file manager, no moving things around afterwards.

You can also paste a link into the Downloads tab, or share a link to Open Reader from another
browser.

## Connecting a server

Open the **Catalogues** tab and tap **+ Add server**. Every server has to pass a connection test
before it can be added, and the test explains what is wrong if it fails.

- **Komga:** enter the server address (for example `http://192.168.1.10:25600`) and either an
  API key or your email and password.
- **OPDS:** enter the catalogue address. For Calibre-Web and Calibre-Web-Automated this is the
  address you normally use with `/opds` on the end, for example
  `http://192.168.1.10:8083/opds`, plus your usual username and password.

Notes:

- The phone has to be able to reach the server, so use the server's network address, not
  `localhost`.
- Your account on the server needs permission to download.
- Books in formats Open Reader cannot open (MOBI and AZW3, for example) are not listed.
- Calibre's own content server is reachable over OPDS only when it does not ask for a password.
  With a password it uses a sign-in method this app does not support; Calibre-Web is the
  simpler route.

## Reading

**Comics.** Tap the right or left side of the page to turn it, and the middle to show the
controls. Pinch or double-tap to zoom. The reader is full screen, uses the whole display
including the camera cutout, and keeps the screen on.

**Books.** Books are shown a page at a time. Swipe, or tap the right or left side, to turn the
page, and tap the middle for the controls: contents, text size, and previous or next section.

## Privacy and security

- **Nothing is reported to anyone.** No accounts, analytics, advertising, crash reporting or
  tracking of any kind.
- **Your sign-ins are encrypted on the phone,** with a key held in Android's keystore, which on
  most phones is dedicated hardware. A copy of the app's data taken off the phone cannot be read
  without that key. This does not protect against something already running as the app on the
  phone itself, such as on a rooted device.
- **A sign-in only ever goes to the server you saved it for.** Covers, downloads and links that a
  catalogue points to on some other server are fetched without it, and it is dropped if a server
  redirects elsewhere.
- **Plain `http://` is allowed,** so that home servers without a certificate work, but anything
  sent over it can be read by others on the same network. The app warns you before you save a
  sign-in for an `http://` address. Use `https://` when your server offers it.
- **No backups.** The app is excluded from cloud backup and device-to-device transfer, so saved
  sign-ins never leave the phone that way. Reading positions and saved servers therefore do not
  carry over to a new phone.
- **Web pages and books are kept away from your files.** Neither the built-in browser nor the
  book reader can read files on the phone, and books cannot run scripts or reach the network.
- **Ad blocking is best-effort,** not a privacy guarantee. It stops most advertising and tracking
  requests; it cannot stop all of them.
- **The diagnostic log stays on the phone.** The app keeps a short record of downloads, imports
  and errors to help track down problems (settings, **Diagnostic log**). It holds file names and
  the names of download sites, never sign-ins, and is only shared if you copy it yourself.

The app contacts three outside services on its own, each for a visible reason:

| Service | When | Why |
|---|---|---|
| archive.org | When the Internet Archive catalogue is open | Listings and cover images |
| duckduckgo.com | When the built-in browser opens | Its home page and searches |
| GitHub | Every few days, when the browser is used | Refreshing the ad-blocking lists |

Each of them sees your network address, as any website you visit does. Everything else the app
connects to is a server or site you chose.

## Building it yourself

You need a JDK (17 or newer) and the Android SDK. No Android Studio is required.

Two parts are native code, built from source as part of the app: the ad-block engine (Rust) and
libarchive, which reads CBR files (C). So you also need:

- Rust, with the Android targets:
  `rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android`
- CMake and make;
- the Android NDK version named in `app/build.gradle.kts`, installed with `sdkmanager`.

The build downloads one pinned libarchive release and checks its SHA-256 before using it.

```bash
./gradlew assembleWebviewDebug
```

The APK is written to `app/build/outputs/apk/webview/debug/`.

**The main build is 64-bit only.** It runs on devices with a 64-bit ARM processor (`arm64-v8a`),
which is nearly every phone and tablet sold in the last several years, and will not install on a
32-bit one. For those there is a separate build:

| Device | Command |
|---|---|
| 64-bit ARM (the main build) | `./gradlew assembleWebviewDebug` |
| 32-bit ARM, older phones and tablets | `./gradlew assembleWebviewDebug -Pabi=armeabi-v7a` |
| 64-bit Intel, emulators and some Chromebooks | `./gradlew assembleWebviewDebug -Pabi=x86_64` |

Each command writes the same file name, so copy an APK elsewhere before building another. A
comma-separated list, such as `-Pabi=arm64-v8a,armeabi-v7a`, puts several in one larger APK.

The project has two build variants that differ only in the browser engine:

| Variant | Browser | Status |
|---|---|---|
| `webview` | The system WebView with Brave's ad-block engine | The main build |
| `ublock` | Firefox's engine with uBlock Origin | Experimental and very large (over 200 MB); not currently maintained |

Run the tests with `./gradlew testWebviewDebugUnitTest`, and the Android checks with
`./gradlew lintWebviewDebug`.

## Status

Open Reader is a personal project, built for personal use and shared in case it is useful to
someone else. It comes with no warranty and no promise of support.

## Licence

Open Reader is free software, licensed under the **GNU General Public License, version 3 or
(at your option) any later version**. See [LICENSE](LICENSE).

It builds on other people's work:

| Component | Used for | Licence |
|---|---|---|
| AndroidX and Jetpack Compose | The app framework and interface | Apache 2.0 |
| OkHttp | Network requests | Apache 2.0 |
| kotlinx.serialization | Reading and saving data | Apache 2.0 |
| pdfbox-android | Extracting text from PDFs | Apache 2.0 |
| libarchive | Reading CBR (RAR) files, built from source | BSD 2-clause |
| junrar | Reading the CBR files libarchive cannot; being phased out | UnRAR licence |
| adblock-rust (Brave) | The ad-block engine, built from source | MPL 2.0 |
| EasyList and EasyPrivacy | Ad-blocking lists, downloaded at run time | GPL 3.0 or CC BY-SA 3.0 |
| uBlock Origin's filter lists | Ad-blocking lists, downloaded at run time | GPL 3.0 |
| Steven Black's hosts list | An ad-blocking list, downloaded at run time | MIT |
| HaGeZi Multi PRO and Pop-Up Ads lists | Ad-blocking lists, downloaded at run time | GPL 3.0 |
| GeckoView and uBlock Origin | The `ublock` variant only | MPL 2.0 and GPL 3.0 |

One thing to know if you redistribute builds: junrar's UnRAR licence carries a restriction that
the GPL does not (its code may not be used to recreate the RAR compression method). CBR files are
read with libarchive, which has no such restriction; junrar remains for now only as a fallback
for archives libarchive cannot read (old-style "solid" RARs), and is due to be removed.
