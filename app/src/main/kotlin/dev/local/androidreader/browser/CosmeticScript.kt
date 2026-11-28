package dev.local.androidreader.browser

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The small scripts the browser runs in a page to hide what the filter lists say to hide.
 *
 * Nothing here gives the page a way to call back into the app: the app runs a script and reads
 * its result, and that is all. What the lists supply is only ever used as a CSS selector for a
 * "do not display" rule; a selector that tries to carry anything more is dropped.
 * No Android dependencies.
 */
object CosmeticScript {
  /** The most class and id names taken from one page, and the longest name accepted. */
  const val MAX_NAMES = 5000
  const val MAX_NAME_LENGTH = 200

  data class Names(val classes: List<String>, val ids: List<String>)

  /**
   * A script that hides everything matching [selectors]. Each selector becomes its own rule in
   * one style sheet the script owns, so a selector the browser does not understand costs only
   * itself. Evaluates to the number of rules added.
   */
  fun hide(selectors: Collection<String>): String {
    val list = JsonArray(selectors.map(::JsonPrimitive)).toString()
    return """(function(s){try{var id='open-reader-hidden',e=document.getElementById(id);""" +
      """if(!e){e=document.createElement('style');e.id=id;(document.head||document.documentElement).appendChild(e);}""" +
      """var sheet=e.sheet;if(!sheet)return 0;var have=e.__have||(e.__have={}),n=0;""" +
      """for(var i=0;i<s.length;i++){var x=s[i];if(have[x]||/[{}]|\/\*/.test(x))continue;have[x]=1;""" +
      """try{sheet.insertRule(x+'{display:none!important}',sheet.cssRules.length);n++}catch(err){}}""" +
      """return n}catch(err){return -1}})($list)"""
  }

  /** A script that evaluates to the class and id names the page uses, as JSON text. */
  val collectNames: String =
    """(function(){try{var c={},d={},n=0,els=document.querySelectorAll('[class],[id]');""" +
      """for(var k=0;k<els.length&&n<${MAX_NAMES * 4};k++){var e=els[k];""" +
      """if(typeof e.id==='string'&&e.id){d[e.id]=1;n++}""" +
      """var l=e.classList;for(var j=0;j<l.length;j++){c[l[j]]=1;n++}}""" +
      """return JSON.stringify({classes:Object.keys(c),ids:Object.keys(d)})}catch(err){return ''}})()"""

  /**
   * Reads what [collectNames] evaluated to. The web view hands a script's result over as JSON, so
   * the text arrives wrapped in a second layer of quoting. The page controls these names, so
   * their number and length are capped.
   */
  fun parseNames(result: String?): Names? =
    runCatching {
        if (result.isNullOrEmpty() || result == "null") return null
        val text = Json.parseToJsonElement(result).jsonPrimitive.content
        if (text.isEmpty()) return null
        val found = Json.parseToJsonElement(text).jsonObject
        fun names(key: String) =
          found.getValue(key).jsonArray.asSequence().map { it.jsonPrimitive.content }.filter { it.length in 1..MAX_NAME_LENGTH }.take(MAX_NAMES).toList()
        Names(names("classes"), names("ids"))
      }
      .getOrNull()
}
