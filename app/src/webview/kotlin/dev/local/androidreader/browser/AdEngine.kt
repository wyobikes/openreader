package dev.local.androidreader.browser

import android.annotation.SuppressLint
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.Closeable
import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Brave's ad-block engine (adblock-rust, MPL 2.0), reached through the small Rust bridge in
 * `native/adblock-bridge`. It understands the full filter-list language of EasyList and uBlock
 * Origin: rules on paths as well as domains, rules that depend on which site is asking,
 * exceptions, and rules that hide parts of a page.
 *
 * Safe to use from several threads at once. Every call fails soft: if the engine is closed or
 * something goes wrong inside it, the answer is "nothing to block, nothing to hide".
 */
class AdEngine private constructor(private var handle: Long) : Closeable {
  enum class Verdict {
    NO_MATCH,
    BLOCK,

    /** A rule says this request must be let through, even if another list would block it. */
    EXCEPTION,
  }

  /** What to hide on one page. */
  data class Cosmetics(
    /** CSS selectors of elements to hide. */
    val hide: List<String>,
    /** Class and id rules that must not be applied on this page; passed back to [genericSelectors]. */
    val exceptions: List<String>,
    /** Script the lists ask to run in the page; empty unless script resources were loaded. */
    val script: String,
    /** The lists say general-purpose hiding rules must not be used on this page. */
    val genericHide: Boolean,
  )

  private val lock = ReentrantReadWriteLock()

  /** [type] is the kind of thing requested, in the lists' own words: `script`, `image`, `xhr`… */
  fun check(url: String, sourceUrl: String, type: String): Verdict =
    lock.read {
      if (handle == 0L) return Verdict.NO_MATCH
      when (nativeCheck(handle, url, sourceUrl, type)) {
        1 -> Verdict.BLOCK
        2 -> Verdict.EXCEPTION
        else -> Verdict.NO_MATCH
      }
    }

  fun cosmetics(url: String): Cosmetics? =
    lock.read {
      if (handle == 0L) return null
      val json = nativeCosmetics(handle, url) ?: return null
      runCatching {
          val found = Json.parseToJsonElement(json).jsonObject
          Cosmetics(
            hide = found.getValue("hide").jsonArray.map { it.jsonPrimitive.content },
            exceptions = found.getValue("exceptions").jsonArray.map { it.jsonPrimitive.content },
            script = found.getValue("script").jsonPrimitive.content,
            genericHide = found.getValue("generichide").jsonPrimitive.boolean,
          )
        }
        .getOrNull()
    }

  /**
   * The general-purpose hiding rules that apply to a page using these class and id names. The
   * lists hold tens of thousands of such rules; asking by name keeps the page from carrying them all.
   */
  fun genericSelectors(classes: Collection<String>, ids: Collection<String>, exceptions: Collection<String>): List<String> =
    lock.read {
      if (handle == 0L) return emptyList()
      fun array(values: Collection<String>) = JsonArray(values.map(::JsonPrimitive))
      val names = JsonObject(mapOf("classes" to array(classes), "ids" to array(ids), "exceptions" to array(exceptions))).toString()
      val json = nativeGenericSelectors(handle, names) ?: return emptyList()
      runCatching { Json.parseToJsonElement(json).jsonArray.map { it.jsonPrimitive.content } }.getOrDefault(emptyList())
    }

  /** The engine in a compact form that [load] reads back much faster than the lists can be parsed. */
  fun serialize(): ByteArray? = lock.read { if (handle == 0L) null else nativeSerialize(handle) }

  /** Gives the engine the named scripts that some rules refer to. [json] is a list of resources. */
  fun useResources(json: String): Boolean = lock.write { handle != 0L && nativeUseResources(handle, json) }

  override fun close() =
    lock.write {
      if (handle != 0L) nativeFree(handle)
      handle = 0L
    }

  companion object {
    /**
     * Whether the engine can be used at all. It cannot when the native library is missing for
     * this phone's processor; the browser then falls back to the domain lists alone.
     */
    val available: Boolean by lazy { runCatching { loadBridge() }.isSuccess }

    // Loading by path happens only in tests on a computer, which point at a build of the bridge
    // for that computer. On a phone the property is never set and the app's own library is used.
    @SuppressLint("UnsafeDynamicallyLoadedCode")
    private fun loadBridge() {
      val path = System.getProperty("adblock.bridge")
      if (path != null) System.load(path) else System.loadLibrary("adblock_bridge")
    }

    /** Builds an engine from filter-list files. Takes a second or two for the full lists. */
    fun build(lists: List<File>): AdEngine? {
      if (!available) return null
      return nativeBuild(lists.map { it.path }.toTypedArray()).takeIf { it != 0L }?.let(::AdEngine)
    }

    /** Reads back an engine saved with [serialize]; null if the data does not fit this version. */
    fun load(saved: ByteArray): AdEngine? {
      if (!available) return null
      return nativeLoad(saved).takeIf { it != 0L }?.let(::AdEngine)
    }

    @JvmStatic private external fun nativeBuild(paths: Array<String>): Long

    @JvmStatic private external fun nativeLoad(saved: ByteArray): Long

    @JvmStatic private external fun nativeSerialize(handle: Long): ByteArray?

    @JvmStatic private external fun nativeUseResources(handle: Long, json: String): Boolean

    @JvmStatic private external fun nativeCheck(handle: Long, url: String, source: String, kind: String): Int

    @JvmStatic private external fun nativeCosmetics(handle: Long, url: String): String?

    @JvmStatic private external fun nativeGenericSelectors(handle: Long, names: String): String?

    @JvmStatic private external fun nativeFree(handle: Long)
  }
}
