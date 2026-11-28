import org.gradle.process.ExecOperations
import java.net.URI
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipInputStream

// Release signing details live in keystore.properties, which is not committed.
// Without that file the release build is left unsigned.
val keystoreFile = rootProject.file("keystore.properties")
val keystore = Properties().apply { if (keystoreFile.exists()) keystoreFile.inputStream().use { load(it) } }

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
}

/**
 * The processor types the app's native code is built for. The main build is 64-bit ARM only
 * (`arm64-v8a`), which is what nearly every current phone and tablet has. `-Pabi=armeabi-v7a`
 * builds the 32-bit version for older devices, `-Pabi=x86_64` one for emulators and Chromebooks,
 * and a comma-separated list puts several in one larger APK.
 */
val supportedAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")
val webviewAbis: List<String> =
  (providers.gradleProperty("abi").orNull?.split(',')?.map { it.trim() } ?: listOf("arm64-v8a")).also { chosen ->
    require(chosen.isNotEmpty() && supportedAbis.containsAll(chosen)) { "-Pabi must be one or more of $supportedAbis, not $chosen" }
  }

/** Where the Rust bridge to Brave's ad-block engine lives. */
val adblockBridgeDir = rootProject.layout.projectDirectory.dir("native/adblock-bridge")

/**
 * Builds the Rust bridge for each kind of Android processor and lays the results out the way
 * the Android build expects native libraries. Needs `cargo` on the PATH with the three Android
 * targets installed (`rustup target add aarch64-linux-android armv7-linux-androideabi
 * x86_64-linux-android`), and the NDK named by `ndkVersion`.
 */
abstract class CargoAndroidTask @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
  @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val sources: DirectoryProperty
  @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE) abstract val manifest: RegularFileProperty
  @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE) abstract val lockFile: RegularFileProperty
  @get:Internal abstract val crateDir: DirectoryProperty
  @get:Internal abstract val ndkDir: DirectoryProperty
  @get:Input abstract val ndkVersion: Property<String>
  @get:Input abstract val minSdk: Property<Int>
  @get:Input abstract val abis: ListProperty<String>
  @get:OutputDirectory abstract val outputDir: DirectoryProperty

  @TaskAction
  fun build() {
    // Android's name for the processor, Rust's name for it, and the NDK compiler that links for it.
    val targets =
      listOf(
        Triple("arm64-v8a", "aarch64-linux-android", "aarch64-linux-android"),
        Triple("armeabi-v7a", "armv7-linux-androideabi", "armv7a-linux-androideabi"),
        Triple("x86_64", "x86_64-linux-android", "x86_64-linux-android"),
      )
    val prebuilt = ndkDir.get().asFile.resolve("toolchains/llvm/prebuilt").listFiles()?.singleOrNull { it.isDirectory }
    checkNotNull(prebuilt) { "The Android NDK ${ndkVersion.get()} is not installed; install it with sdkmanager \"ndk;${ndkVersion.get()}\"" }
    val out = outputDir.get().asFile
    out.deleteRecursively()
    for ((abi, rustTarget, clang) in targets.filter { it.first in abis.get() }) {
      exec.exec {
        workingDir = crateDir.get().asFile
        commandLine("cargo", "build", "--release", "--locked", "--target", rustTarget)
        environment("CARGO_TARGET_${rustTarget.uppercase().replace('-', '_')}_LINKER", prebuilt.resolve("bin/$clang${minSdk.get()}-clang").path)
      }
      val built = crateDir.get().asFile.resolve("target/$rustTarget/release/libadblock_bridge.so")
      built.copyTo(out.resolve("$abi/libadblock_bridge.so"), overwrite = true)
    }
  }
}

val adblockBridgeAndroid =
  tasks.register<CargoAndroidTask>("adblockBridgeAndroid") {
    sources = adblockBridgeDir.dir("src")
    manifest = adblockBridgeDir.file("Cargo.toml")
    lockFile = adblockBridgeDir.file("Cargo.lock")
    crateDir = adblockBridgeDir
    ndkDir = androidComponents.sdkComponents.ndkDirectory
    ndkVersion = android.ndkVersion
    minSdk = 24
    abis = webviewAbis
    outputDir = layout.buildDirectory.dir("generated/adblockJniLibs")
  }

/** Where the C bridge to libarchive lives. */
val archiveBridgeDir = rootProject.layout.projectDirectory.dir("native/archive-bridge")

/** Downloads a libarchive release, checks its SHA-256, and unpacks it. */
abstract class FetchSourceTask @Inject constructor(private val archives: ArchiveOperations, private val files: FileSystemOperations) : DefaultTask() {
  @get:Input abstract val url: Property<String>
  @get:Input abstract val sha256: Property<String>
  @get:OutputDirectory abstract val outputDir: DirectoryProperty

  @TaskAction
  fun fetch() {
    val bytes = URI(url.get()).toURL().openStream().use { it.readBytes() }
    val actual = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    check(actual == sha256.get()) { "Checksum mismatch for ${url.get()}: expected ${sha256.get()}, got $actual" }
    val tarball = temporaryDir.resolve("source.tar.gz").apply { writeBytes(bytes) }
    files.sync {
      from(archives.tarTree(archives.gzip(tarball)))
      into(outputDir)
    }
  }
}

// libarchive (BSD licence), pinned to a release and verified before it is built.
val libarchiveVersion = "3.8.11"
val fetchLibarchive =
  tasks.register<FetchSourceTask>("fetchLibarchive") {
    url = "https://github.com/libarchive/libarchive/releases/download/v$libarchiveVersion/libarchive-$libarchiveVersion.tar.gz"
    sha256 = "900fe9fc7237c2b04f090f3c3648de8fe597525771f5035016537ce2d667d12b"
    outputDir = layout.buildDirectory.dir("libarchive-source")
  }

/**
 * Builds libarchive and the bridge with CMake: for each kind of Android processor when [ndkDir]
 * is set, or for this computer when it is not. Needs `cmake` and `make` on the PATH.
 */
abstract class CmakeBridgeTask @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
  @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val bridgeSources: DirectoryProperty
  @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val librarySources: DirectoryProperty
  @get:Input abstract val libraryFolder: Property<String>
  @get:Internal abstract val ndkDir: DirectoryProperty
  @get:Input @get:Optional abstract val ndkVersion: Property<String>
  @get:Input abstract val abis: ListProperty<String>
  @get:Input abstract val javaHome: Property<String>
  @get:Internal abstract val workDir: DirectoryProperty
  @get:OutputDirectory abstract val outputDir: DirectoryProperty

  @TaskAction
  fun build() {
    val out = outputDir.get().asFile
    out.deleteRecursively()
    val library = librarySources.get().asFile.resolve(libraryFolder.get())
    // An empty list of processor types means "this computer".
    for (abi in abis.get().ifEmpty { listOf("host") }) {
      val buildDir = workDir.get().asFile.resolve(abi)
      val target =
        if (abi == "host") listOf("-DJAVA_HOME=${javaHome.get()}")
        else listOf(
          "-DCMAKE_TOOLCHAIN_FILE=${ndkDir.get().asFile.resolve("build/cmake/android.toolchain.cmake")}",
          "-DANDROID_ABI=$abi",
          "-DANDROID_PLATFORM=android-24",
        )
      exec.exec {
        commandLine(
          listOf("cmake", "-S", bridgeSources.get().asFile.path, "-B", buildDir.path, "-G", "Unix Makefiles", "-DCMAKE_BUILD_TYPE=MinSizeRel", "-DLIBARCHIVE_SOURCE_DIR=$library") + target
        )
      }
      exec.exec { commandLine("cmake", "--build", buildDir.path, "--target", "archive_bridge", "--parallel") }
      buildDir.resolve("libarchive_bridge.so").copyTo(out.resolve(if (abi == "host") "libarchive_bridge.so" else "$abi/libarchive_bridge.so"), overwrite = true)
    }
  }
}

val archiveBridgeAndroid =
  tasks.register<CmakeBridgeTask>("archiveBridgeAndroid") {
    bridgeSources = archiveBridgeDir
    librarySources = fetchLibarchive.flatMap { it.outputDir }
    libraryFolder = "libarchive-$libarchiveVersion"
    ndkDir = androidComponents.sdkComponents.ndkDirectory
    ndkVersion = android.ndkVersion
    abis = webviewAbis
    javaHome = System.getProperty("java.home")
    workDir = layout.buildDirectory.dir("archive-bridge/android")
    outputDir = layout.buildDirectory.dir("generated/archiveJniLibs")
  }

/** The same bridge built for this computer, so the unit tests can read real archives. */
val archiveBridgeHost =
  tasks.register<CmakeBridgeTask>("archiveBridgeHost") {
    bridgeSources = archiveBridgeDir
    librarySources = fetchLibarchive.flatMap { it.outputDir }
    libraryFolder = "libarchive-$libarchiveVersion"
    abis = emptyList<String>()
    javaHome = System.getProperty("java.home")
    workDir = layout.buildDirectory.dir("archive-bridge/host-work")
    outputDir = layout.buildDirectory.dir("archive-bridge/host")
  }

/** The same bridge built for this computer, so the unit tests can run the real engine. */
val adblockBridgeHost =
  tasks.register<Exec>("adblockBridgeHost") {
    workingDir = adblockBridgeDir.asFile
    commandLine("cargo", "build", "--release", "--locked")
    inputs.dir(adblockBridgeDir.dir("src"))
    inputs.files(adblockBridgeDir.file("Cargo.toml"), adblockBridgeDir.file("Cargo.lock"))
    outputs.file(adblockBridgeDir.file("target/release/${System.mapLibraryName("adblock_bridge")}"))
  }

// APKs come out as openreader-<variant>-<build type>.apk.
base { archivesName = "openreader" }

android {
  namespace = "dev.local.androidreader"
  // Compiled against Android 17's second minor release, which the current UI libraries require.
  // This does not affect which phones the app runs on (see minSdk).
  compileSdk {
    version = release(37) { minorApiLevel = 2 }
  }
  // The ad-block engine is native code, built with this NDK (see CargoAndroidTask below).
  ndkVersion = "30.0.16248370"
  defaultConfig {
    applicationId = "dev.local.androidreader"
    minSdk = 24
    targetSdk = 37
    versionCode = 1
    versionName = "1.0"
  }

  signingConfigs {
    if (keystoreFile.exists()) {
      create("release") {
        storeFile = file(keystore.getProperty("storeFile"))
        storePassword = keystore.getProperty("storePassword")
        keyAlias = keystore.getProperty("keyAlias")
        keyPassword = keystore.getProperty("keyPassword")
      }
    }
  }

  buildTypes {
    release {
      signingConfig = signingConfigs.findByName("release")
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  testOptions {
    unitTests.all {
      // `-Plive` turns on tests that talk to real servers.
      it.systemProperty("live", providers.gradleProperty("live").isPresent.toString())
      // The ad-block engine is native code; tests use a build of it for this computer.
      it.dependsOn(adblockBridgeHost, archiveBridgeHost)
      it.systemProperty("archive.bridge", layout.buildDirectory.file("archive-bridge/host/libarchive_bridge.so").get().asFile.path)
      it.systemProperty("adblock.bridge", adblockBridgeDir.file("target/release/${System.mapLibraryName("adblock_bridge")}").asFile.path)
      it.testLogging.showStandardStreams = true
    }
  }
  // Two builds of the same app that differ only in the in-app browser engine.
  flavorDimensions += "browser"
  productFlavors {
    // System WebView with a host blocklist: small and simple.
    create("webview") {
      dimension = "browser"
      applicationIdSuffix = ".webview"
      resValue("string", "app_name", "Open Reader")
      ndk { abiFilters += webviewAbis }
    }
    // Firefox's engine (GeckoView) running the real uBlock Origin: much larger.
    create("ublock") {
      dimension = "browser"
      applicationIdSuffix = ".ublock"
      minSdk = 26
      resValue("string", "app_name", "Open Reader (uBlock)")
      ndk { abiFilters += "arm64-v8a" }
    }
  }

  lint {
    // Narrow, documented exceptions live in lint.xml; everything else is reported.
    lintConfig = file("lint.xml")
  }

  buildFeatures {
    compose = true
    aidl = false
    buildConfig = false
    resValues = true
    shaders = false
  }

  packaging {
    resources {
      excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
  }
}

kotlin {
  jvmToolchain(17)
}

/** Downloads a browser extension package, checks its SHA-256, and unpacks it as an app asset. */
abstract class FetchExtensionTask : DefaultTask() {
  @get:Input abstract val url: Property<String>
  @get:Input abstract val sha256: Property<String>
  @get:Input abstract val folder: Property<String>
  @get:OutputDirectory abstract val outputDir: DirectoryProperty

  @TaskAction
  fun fetch() {
    val bytes = URI(url.get()).toURL().openStream().use { it.readBytes() }
    val actual = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    check(actual == sha256.get()) { "Checksum mismatch for ${url.get()}: expected ${sha256.get()}, got $actual" }

    val root = outputDir.get().asFile
    root.deleteRecursively()
    val target = root.resolve(folder.get()).canonicalFile
    ZipInputStream(bytes.inputStream()).use { zip ->
      generateSequence { zip.nextEntry }.forEach { entry ->
        val out = target.resolve(entry.name).canonicalFile
        check(out.startsWith(target)) { "Unsafe path in archive: ${entry.name}" }
        // Signature files only matter for a packed extension.
        if (entry.isDirectory || entry.name.startsWith("META-INF/")) return@forEach
        out.parentFile.mkdirs()
        out.outputStream().use { zip.copyTo(it) }
      }
    }
  }
}

// uBlock Origin (GPLv3), pinned to a release and verified before it is bundled.
val fetchUblock =
  tasks.register<FetchExtensionTask>("fetchUblockOrigin") {
    url = "https://github.com/gorhill/uBlock/releases/download/1.77.0/uBlock0_1.77.0.firefox.signed.xpi"
    sha256 = "894ea48dedd26a637ab98ba627ae70b7ed94798eabfd4b089f5e5e73524a24eb"
    folder = "ublock"
    outputDir = layout.buildDirectory.dir("generated/ublockAssets")
  }

androidComponents {
  onVariants(selector().withFlavor("browser" to "ublock")) { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(fetchUblock, FetchExtensionTask::outputDir)
  }
  onVariants(selector().withFlavor("browser" to "webview")) { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(adblockBridgeAndroid, CargoAndroidTask::outputDir)
  }
  // RAR reading is part of every variant.
  onVariants { variant -> variant.sources.jniLibs?.addGeneratedSourceDirectory(archiveBridgeAndroid, CmakeBridgeTask::outputDir) }
}

dependencies {
  "ublockImplementation"(libs.geckoview.arm64)

  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  // Core Android dependencies
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)

  // Arch Components
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)

  // Compose
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.material.icons.core)
  // Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)
  // Instrumented tests
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  // Local tests: jUnit, coroutines, Android runner
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)

  // Instrumented tests: jUnit rules and runners
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.espresso.core)

  // Networking, storage, background work
  implementation(libs.okhttp)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.androidx.work.runtime)
  implementation(libs.junrar)
  // Text extraction for the PDF to EPUB conversion
  implementation(libs.pdfbox.android)
  testImplementation(libs.okhttp.mockwebserver)

  // Navigation
  implementation(libs.androidx.navigation3.ui)
  implementation(libs.androidx.navigation3.runtime)
  implementation(libs.androidx.lifecycle.viewmodel.navigation3)
}
