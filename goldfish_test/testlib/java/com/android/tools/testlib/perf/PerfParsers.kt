/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.tools.testlib.perf

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.io.StringReader
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.TreeMap
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource

object PerfParsers {
  const val METRIC_PREFIX = "result_"
  const val INFO_PREFIX = "result_Info"

  val FD_CATEGORIES = listOf("dmabuf", "memfd", "sync_file", "ashmem", "anon_inode")

  const val GFXBENCH_LOGCAT_TAG = "_logcat_:"
  const val TFW_RESULT_ACTION = "net.kishonti.testfw.ACTION_TFW_RESULT"
  const val THREEDMARK_LICENSE_FAILURE_TEXT = "License does not allow running a automated runs"
  const val THREEDMARK_COMPLETED_STATE = "BENCHMARK_COMPLETED"
  const val ADBD_ECHO_TEXT = "adbd service requested"
  const val STAT_FORMAT = "%U|%a|%F|%n"

  val GUEST_INFO_PROPS =
    mapOf(
      "ro.build.fingerprint" to "GuestFingerprint",
      "ro.build.id" to "GuestBuildId",
      "ro.build.version.incremental" to "GuestIncremental",
      "ro.build.version.sdk" to "GuestSdk",
      "ro.build.version.release" to "GuestRelease",
    )

  private val NON_ALNUM_RE = Regex("[^A-Za-z0-9]+")
  private val INT_RE = Regex("[+-]?\\d+")
  private val METRIC_NAME_RE = Regex("result_[A-Za-z0-9]+")

  private val SCORE_TAG_RE = Regex("Score(ForPass|P|PForPass)?$")
  private val FPS_TAG_RE = Regex("(GraphicsTest\\d|Gt\\d)")
  private val SUBTEST_RE =
    Regex("(gt\\d|graphicstest\\d|physics|graphics|cpu)", RegexOption.IGNORE_CASE)
  private val GT_RE = Regex("Gt\\d")
  private val GRAPHICS_TEST_RE = Regex("GraphicsTest\\d")

  private val THREEDMARK_SKIP_TAGS =
    setOf(
      "passIndex",
      "benchmarkRunId",
      "name",
      "value",
      "status",
      "primary_result",
      "secondary_results",
      "settings",
    )

  private val LICENSE_KEY_TAG_RE =
    Regex(
      "(<name>\\s*license_key\\s*</name>\\s*<value>)(.*?)(</value>)",
      setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
  private val THREEDMARK_KEY_RE = Regex("\\b3DA-[A-Z0-9-]{4,}\\b")

  private val MEMAVAILABLE_RE = Regex("^MemAvailable:\\s*(\\d+)\\s*kB", RegexOption.MULTILINE)
  private val GFXINFO_TOTAL_RE = Regex("Total frames rendered:\\s*(\\d+)")
  private val GFXINFO_JANK_RE = Regex("Janky frames:\\s*(\\d+)\\s*\\(([\\d.]+)%\\)")
  private val LOGCAT_LINE_RE =
    Regex(
      "^(?<date>\\d\\d-\\d\\d)\\s+(?<time>[\\d:.]+)\\s+(?<pid>\\d+)\\s+(?<tid>\\d+)\\s+" +
        "(?<level>[VDIWEFS])\\s+(?<tag>.*?)\\s*:\\s(?<msg>.*)$"
    )
  private val OCTAL_MODE_RE = Regex("[0-7]{3,4}")

  private val EMU_LEGACY_VERSION_RE = Regex("^(\\d+\\.\\d+\\.\\d+)\\.0$")
  private val GETPROP_RE = Regex("^\\[([^\\]]+)\\]:\\s*\\[(.*?)\\]\\s*$", RegexOption.MULTILINE)
  private val GLES_RENDERER_RE =
    Regex("^[ \\t]*GLES:[ \\t]*(\\S[^\\r\\n]*?)[ \\t]*\\r?$", RegexOption.MULTILINE)
  private val VULKAN_INITIALIZED_RE =
    Regex(
      "^[ \\t]*Vulkan device initialized:[ \\t]*(1|true)\\b",
      setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
    )
  private val VIRTIO_SCSI_RE = Regex("virtio\\s+scsi", RegexOption.IGNORE_CASE)
  private val VENDOR_NOISE_RE =
    Regex(
      "\\b(corporation|corp\\.?|inc\\.?|incorporated|co\\.?|ltd\\.?|limited|technology|technologies|computer)\\b|\\([^)]*\\)|\\[[^\\]]*\\]",
      RegexOption.IGNORE_CASE,
    )
  private val AMD_VENDOR_RE = Regex("advanced\\s+micro\\s+devices", RegexOption.IGNORE_CASE)
  private val DUPLICATE_LEADING_WORD_RE = Regex("^(\\S+)\\s+\\1\\b", RegexOption.IGNORE_CASE)

  private val gson: Gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

  // -------------------------------------------------------------------------
  // Naming & numbers
  // -------------------------------------------------------------------------

  /**
   * Turns `vulkan_5_normal_off` into `Vulkan5NormalOff`.
   *
   * Non-alphanumeric characters act as separators. Already capitalized parts keep their inner
   * casing (`WildLife` -> `WildLife`).
   */
  fun camelCase(name: String): String {
    return name
      .split(NON_ALNUM_RE)
      .filter { it.isNotEmpty() }
      .joinToString("") { part -> part[0].uppercaseChar() + part.substring(1) }
  }

  /** Builds a `result_<CamelParts>` metric name. */
  fun metricName(vararg parts: String): String {
    return METRIC_PREFIX + parts.joinToString("") { camelCase(it) }
  }

  /** Best-effort conversion of a value to [Long] or [Double], or `null` if not numeric. */
  fun toNumber(value: Any?): Number? {
    return when (value) {
      null -> null
      is Boolean -> if (value) 1L else 0L
      is Byte, is Short, is Int, is Long -> (value as Number).toLong()
      is Float -> value.toDouble()
      is Double -> value
      is Number -> value
      is JsonPrimitive -> {
        when {
          value.isBoolean -> if (value.asBoolean) 1L else 0L
          value.isNumber -> toNumber(value.asString)
          value.isString -> toNumber(value.asString)
          else -> null
        }
      }
      else -> {
        val text = value.toString().trim().replace(",", "")
        if (text.isEmpty()) return null
        if (INT_RE.matches(text)) {
          text.toLongOrNull() ?: text.toDoubleOrNull()?.takeIf { it.isFinite() }
        } else {
          text.toDoubleOrNull()?.takeIf { it.isFinite() }
        }
      }
    }
  }

  // -------------------------------------------------------------------------
  // GFXBench
  // -------------------------------------------------------------------------

  data class GfxbenchResult(
    val testId: String?,
    val status: String?,
    val errorString: String?,
    val score: Number?,
    val unit: String?,
    val fps: Double?,
    val frameCount: Long?,
    val loadTimeMs: Long?,
    val measuredTimeMs: Long?,
    val elapsedTimeMs: Long?,
  )

  private fun jsonStringOrNull(obj: JsonObject?, key: String): String? {
    val el = obj?.get(key) ?: return null
    if (el.isJsonNull) return null
    return if (el.isJsonPrimitive) el.asString else el.toString()
  }

  private fun jsonNumberOrNull(obj: JsonObject?, key: String): Number? {
    val el = obj?.get(key) ?: return null
    if (el.isJsonNull) return null
    return toNumber(el)
  }

  private fun parseGfxbenchEntry(obj: JsonObject): GfxbenchResult {
    val gfxEl = obj.get("gfx_result")
    val gfx = if (gfxEl != null && gfxEl.isJsonObject) gfxEl.asJsonObject else null
    return GfxbenchResult(
      testId = jsonStringOrNull(obj, "test_id"),
      status = jsonStringOrNull(obj, "status"),
      errorString = jsonStringOrNull(obj, "error_string"),
      score = jsonNumberOrNull(obj, "score"),
      unit = jsonStringOrNull(obj, "unit"),
      fps = jsonNumberOrNull(gfx, "fps")?.toDouble(),
      frameCount = jsonNumberOrNull(gfx, "frame_count")?.toLong(),
      loadTimeMs = jsonNumberOrNull(obj, "load_time")?.toLong(),
      measuredTimeMs = jsonNumberOrNull(obj, "measured_time")?.toLong(),
      elapsedTimeMs = jsonNumberOrNull(obj, "elapsed_time")?.toLong(),
    )
  }

  /** Normalizes a GFXBench `results.json` document (or `_logcat_` JSON). */
  fun parseGfxbenchResults(jsonText: String): List<GfxbenchResult> {
    val root =
      runCatching { JsonParser.parseString(jsonText) }
        .getOrElse { throw IllegalArgumentException("Invalid GFXBench JSON document", it) }
    require(root.isJsonObject) { "GFXBench results document must be a JSON object" }
    val resultsEl = root.asJsonObject.get("results")
    require(resultsEl != null && resultsEl.isJsonArray) {
      "GFXBench results document has no 'results' list"
    }
    return resultsEl.asJsonArray.mapNotNull { el ->
      if (el.isJsonObject) parseGfxbenchEntry(el.asJsonObject) else null
    }
  }

  /** Parses a GFXBench `results.json` file on disk. */
  fun parseGfxbenchResultsJson(path: Path): List<GfxbenchResult> {
    return parseGfxbenchResults(Files.readString(path, StandardCharsets.UTF_8))
  }

  /** Finds the end index (inclusive `}`) of a JSON object starting at [startIndex], or `-1`. */
  private fun findJsonObjectEnd(text: String, startIndex: Int): Int {
    if (startIndex < 0 || startIndex >= text.length || text[startIndex] != '{') return -1
    var depth = 0
    var inString = false
    var escaped = false
    for (i in startIndex until text.length) {
      val c = text[i]
      if (inString) {
        if (escaped) {
          escaped = false
        } else if (c == '\\') {
          escaped = true
        } else if (c == '"') {
          inString = false
        }
        continue
      }
      when (c) {
        '"' -> inString = true
        '{' -> depth++
        '}' -> {
          depth--
          if (depth == 0) return i
        }
      }
    }
    return -1
  }

  /** Yields every valid top-level JSON object substring found inside [text]. */
  fun extractJsonObjects(text: String): List<JsonObject> {
    val out = mutableListOf<JsonObject>()
    var idx = 0
    while (idx < text.length) {
      val start = text.indexOf('{', idx)
      if (start < 0) break
      val end = findJsonObjectEnd(text, start)
      if (end < 0) {
        idx = start + 1
        continue
      }
      val slice = text.substring(start, end + 1)
      val parsed = runCatching { JsonParser.parseString(slice) }.getOrNull()
      if (parsed != null && parsed.isJsonObject) {
        out.add(parsed.asJsonObject)
        idx = end + 1
      } else {
        idx = start + 1
      }
    }
    return out
  }

  /**
   * Reconstructs the GFXBench result JSON dumped to logcat under the `_logcat_:` tag, returning the
   * raw JSON text of the last complete document containing `"results"`, or `null` if none exists.
   */
  fun gfxbenchLogcatJson(logcat: String): String? {
    val fragments = mutableListOf<String>()
    for (line in logcat.lineSequence()) {
      val pos = line.indexOf(GFXBENCH_LOGCAT_TAG)
      if (pos < 0) continue
      fragments.add(line.substring(pos + GFXBENCH_LOGCAT_TAG.length).trimEnd('\r'))
    }
    if (fragments.isEmpty()) return null
    val blob = fragments.joinToString("\n")
    val candidates = extractJsonObjects(blob).filter { it.has("results") }
    return candidates.lastOrNull()?.toString()
  }

  /** Parses GFXBench results out of a logcat dump (`_logcat_:` JSON). */
  fun parseGfxbenchLogcat(logcat: String): List<GfxbenchResult> {
    val json =
      gfxbenchLogcatJson(logcat)
        ?: throw IllegalArgumentException("No GFXBench '_logcat_' result document found in logcat")
    return parseGfxbenchResults(json)
  }

  /**
   * Checks whether [TFW_RESULT_ACTION] (`net.kishonti.testfw.ACTION_TFW_RESULT`) appeared in
   * logcat, ignoring `adbd service requested` command echoes.
   */
  fun hasGfxbenchTfwResult(
    logcat: String,
    tags: Collection<String>? = listOf("XXX", "TestSession", "ActivityManager", "BroadcastQueue"),
  ): Boolean {
    return logcatHasMarker(logcat, TFW_RESULT_ACTION, tags)
  }

  /**
   * Extracts GFXBench results from logcat, checking `_logcat_:` JSON dumps first and falling back
   * to any non-`adbd` JSON payload on `ACTION_TFW_RESULT` lines.
   */
  fun parseGfxbenchTfwResultLogcat(logcat: String): List<GfxbenchResult> {
    gfxbenchLogcatJson(logcat)?.let { return parseGfxbenchResults(it) }
    val tfwLines =
      logcat
        .lineSequence()
        .filter { line ->
          line.contains(TFW_RESULT_ACTION) && !line.contains(ADBD_ECHO_TEXT)
        }
        .filter { line ->
          val fields = splitLogcatLine(line)
          fields == null || !fields.tag.equals("adbd", ignoreCase = true)
        }
        .joinToString("\n")
    val fallbackDoc = extractJsonObjects(tfwLines).lastOrNull { it.has("results") }
    if (fallbackDoc != null) {
      return parseGfxbenchResults(fallbackDoc.toString())
    }
    throw IllegalArgumentException("No GFXBench '_logcat_' or ACTION_TFW_RESULT result found in logcat")
  }

  /** Builds `result_<Prefix><TestId><Metric>` values for a GFXBench test id. */
  fun gfxbenchMetrics(
    results: List<GfxbenchResult>,
    testId: String,
    prefix: String = "Gfxbench",
  ): Map<String, Number> {
    val match =
      results.filter { it.testId == testId }.ifEmpty {
        if (results.size == 1) results else emptyList()
      }
    require(match.isNotEmpty()) { "No GFXBench result for test id '$testId' in $results" }
    val result = match[0]
    val status = (result.status ?: "").uppercase()
    val error = (result.errorString ?: "").trim()
    val okStatuses = setOf("OK", "SUCCESS", "PASSED", "COMPLETED")
    require((status.isEmpty() || status in okStatuses) && error.isEmpty()) {
      "GFXBench '$testId' finished with status ${status.ifEmpty { "?" }}: " +
        error.ifEmpty { "no error string" }
    }
    val base = metricName(prefix, testId)
    val metrics = linkedMapOf<String, Number>()
    result.fps?.let { metrics[base + "Fps"] = it }
    result.loadTimeMs?.let { metrics[base + "LoadTimeMs"] = it }
    return metrics
  }

  // -------------------------------------------------------------------------
  // 3DMark / XML / Secret redaction
  // -------------------------------------------------------------------------

  data class ThreeDMarkResult(
    val scores: Map<String, Number>,
    val fps: Map<String, Double>,
    val status: Map<String, Long?>,
    val failed: List<String>,
    val fsmState: String?,
  )

  /** Creates a [DocumentBuilderFactory] hardened against XXE / external DTD attacks. */
  fun newSafeDocumentBuilderFactory(): DocumentBuilderFactory {
    return DocumentBuilderFactory.newInstance().apply {
      setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
      setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
      setFeature("http://xml.org/sax/features/external-general-entities", false)
      setFeature("http://xml.org/sax/features/external-parameter-entities", false)
      setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
      isXIncludeAware = false
      isExpandEntityReferences = false
      runCatching { setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "") }
      runCatching { setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "") }
    }
  }

  private fun directChildElements(parent: Element, tagName: String? = null): List<Element> {
    val out = mutableListOf<Element>()
    val children = parent.childNodes
    for (i in 0 until children.length) {
      val node = children.item(i)
      if (node.nodeType == Node.ELEMENT_NODE) {
        val el = node as Element
        if (tagName == null || el.tagName == tagName) {
          out.add(el)
        }
      }
    }
    return out
  }

  private fun directChildText(parent: Element, tagName: String): String? {
    return directChildElements(parent, tagName).firstOrNull()?.textContent
  }

  /**
   * Parses a 3DMark for Android `Result.xml` or `Arielle.xml` document.
   *
   * Uses safe XML parsing with DOCTYPE/XXE disabled.
   */
  fun parse3dmarkResultXml(xmlText: String): ThreeDMarkResult {
    val doc = newSafeDocumentBuilderFactory().newDocumentBuilder().parse(InputSource(StringReader(xmlText)))
    val resultNodes = doc.getElementsByTagName("result")
    require(resultNodes.length > 0) { "No <result> elements in 3DMark result document" }

    val scores = linkedMapOf<String, Number>()
    val status = linkedMapOf<String, Long?>()
    val fps = linkedMapOf<String, Double>()
    val failed = mutableListOf<String>()
    var fsmState: String? = null

    fun setStatus(key: String, statusEl: Element) {
      val code = toNumber(statusEl.getAttribute("code").takeIf { it.isNotEmpty() })?.toLong()
      status[key] = code
      if (code != null && code != 0L && key !in failed) {
        failed.add(key)
      }
    }

    for (i in 0 until resultNodes.length) {
      val result = resultNodes.item(i) as? Element ?: continue
      val name = (directChildText(result, "name") ?: "").trim()
      if (name.isNotEmpty()) {
        val value = toNumber((directChildText(result, "value") ?: "").trim())
        if (value != null) {
          scores[name] = value
        }
      } else {
        for (child in directChildElements(result)) {
          val tag = child.tagName
          if (tag in THREEDMARK_SKIP_TAGS || tag.startsWith("mobileSystemInfo_")) continue
          val num = toNumber((child.textContent ?: "").trim()) ?: continue
          when {
            SCORE_TAG_RE.containsMatchIn(tag) -> scores[tag] = num
            FPS_TAG_RE.containsMatchIn(tag) -> fps[tag] = num.toDouble()
          }
        }
      }

      var key = name
      for (primary in directChildElements(result, "primary_result")) {
        if (!primary.getAttribute("unit").equals("fps", ignoreCase = true)) continue
        val fpsVal = toNumber((primary.textContent ?: "").trim())?.toDouble()
        val fpsKey =
          primary.getAttribute("result_type").takeIf { it.isNotEmpty() }
            ?: name.takeIf { it.isNotEmpty() }
            ?: "fps"
        if (fpsVal != null) {
          fps[fpsKey] = fpsVal
        }
        if (key.isEmpty()) key = fpsKey
      }

      for (statusEl in directChildElements(result, "status")) {
        setStatus(key.ifEmpty { "result#${status.size}" }, statusEl)
      }
    }

    val stateNodes = doc.getElementsByTagName("execution_state")
    if (stateNodes.length > 0) {
      val stateEl = stateNodes.item(0) as? Element
      fsmState = stateEl?.getAttribute("fsm_state")?.takeIf { it.isNotEmpty() }
      if (fsmState != null && fsmState != THREEDMARK_COMPLETED_STATE) {
        failed.add("fsm_state=$fsmState")
      }
    }

    return ThreeDMarkResult(
      scores = scores,
      fps = fps,
      status = status,
      failed = failed,
      fsmState = fsmState,
    )
  }

  /** Merges two parsed 3DMark result documents; entries of [preferred] win. */
  fun merge3dmarkResults(preferred: ThreeDMarkResult?, other: ThreeDMarkResult?): ThreeDMarkResult {
    val scores = linkedMapOf<String, Number>()
    val status = linkedMapOf<String, Long?>()
    val fps = linkedMapOf<String, Double>()
    val failed = mutableListOf<String>()
    var fsmState: String? = null

    for (doc in listOfNotNull(preferred, other)) {
      for ((k, v) in doc.scores) scores.putIfAbsent(k, v)
      for ((k, v) in doc.status) status.putIfAbsent(k, v)
      for ((k, v) in doc.fps) fps.putIfAbsent(k, v)
      for (f in doc.failed) {
        if (f !in failed) failed.add(f)
      }
      if (fsmState == null) fsmState = doc.fsmState
    }

    return ThreeDMarkResult(
      scores = scores,
      fps = fps,
      status = status,
      failed = failed,
      fsmState = fsmState,
    )
  }

  /** Builds `result_3DMark<Benchmark>Score`, `...Fps`, and sub-test metrics. */
  fun threeDMarkMetrics(
    parsed: ThreeDMarkResult,
    benchmark: String,
    prefix: String = "3DMark",
  ): Map<String, Number> {
    val scores = parsed.scores
    val scoreNames =
      scores.keys.filter { SCORE_TAG_RE.containsMatchIn(it) && !it.contains("ForPass") }
    val overall =
      scoreNames
        .filter { !SUBTEST_RE.containsMatchIn(it) }
        .sortedBy {
          when {
            "3DMarkScore" in it -> 0
            "OverallScore" in it -> 1
            else -> 2
          }
        }
    val chosen = overall.firstOrNull() ?: scoreNames.firstOrNull()
    val base = metricName(prefix, benchmark)
    val metrics = linkedMapOf<String, Number>()
    if (chosen != null) {
      metrics[base + "Score"] = scores.getValue(chosen)
    }
    if (parsed.fps.isNotEmpty()) {
      val fpsNames =
        parsed.fps.keys.sortedBy {
          when {
            GT_RE.containsMatchIn(it) -> 0
            GRAPHICS_TEST_RE.containsMatchIn(it) -> 1
            else -> 2
          }
        }
      metrics[base + "Fps"] = parsed.fps.getValue(fpsNames[0])
    }
    for (name in scoreNames) {
      if (name != chosen && SUBTEST_RE.containsMatchIn(name)) {
        metrics[base + camelCase(name)] = scores.getValue(name)
      }
    }
    return metrics
  }

  /** Escapes XML special characters (`&`, `<`, `>`, `"`, `'`) in [text]. */
  fun escapeXml(text: String): String {
    val sb = StringBuilder(text.length)
    for (ch in text) {
      when (ch) {
        '&' -> sb.append("&amp;")
        '<' -> sb.append("&lt;")
        '>' -> sb.append("&gt;")
        '"' -> sb.append("&quot;")
        '\'' -> sb.append("&apos;")
        else -> sb.append(ch)
      }
    }
    return sb.toString()
  }

  /**
   * Redacts [secret] (and `<name>license_key</name><value>...</value>` / `3DA-...` tokens) from
   * [text] so license keys never appear in logs, errors, or saved artifacts.
   */
  fun redactSecret(text: String, secret: String?, mask: String = "***"): String {
    var masked = text
    if (!secret.isNullOrEmpty()) {
      masked = masked.replace(secret, mask)
    }
    val escapedMask = Regex.escapeReplacement(mask)
    masked = LICENSE_KEY_TAG_RE.replace(masked, "\$1$escapedMask\$3")
    masked = THREEDMARK_KEY_RE.replace(masked, "3DA-***")
    return masked
  }

  /** Nullable overload of [redactSecret] matching Python's `mask_license_key(None, key) -> None`. */
  @JvmName("redactSecretNullable")
  fun redactSecret(text: String?, secret: String?, mask: String = "***"): String? {
    return if (text == null) null else redactSecret(text, secret, mask)
  }

  /**
   * Returns [benchmarkXml] with the `license_key` setting set to [key] (removing placeholder
   * comments, or appending `<setting><name>license_key</name><value>...</value></setting>` to
   * `<settings>` if absent).
   */
  fun injectLicenseKey(benchmarkXml: String, key: String): String {
    val doc =
      newSafeDocumentBuilderFactory().newDocumentBuilder().parse(InputSource(StringReader(benchmarkXml)))
    val root = doc.documentElement
    var settings = directChildElements(root, "settings").firstOrNull()
    if (settings == null) {
      settings = doc.createElement("settings")
      root.appendChild(settings)
    }
    var target: Element? =
      directChildElements(settings, "setting").firstOrNull { setting ->
        (directChildText(setting, "name") ?: "").trim() == "license_key"
      }
    if (target == null) {
      target = doc.createElement("setting")
      val nameEl = doc.createElement("name")
      nameEl.textContent = "license_key"
      target.appendChild(nameEl)
      settings.appendChild(target)
    }
    var valueEl = directChildElements(target, "value").firstOrNull()
    if (valueEl == null) {
      valueEl = doc.createElement("value")
      target.appendChild(valueEl)
    }
    while (valueEl.hasChildNodes()) {
      valueEl.removeChild(valueEl.firstChild)
    }
    valueEl.textContent = key

    val tf =
      TransformerFactory.newInstance().apply {
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        runCatching { setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "") }
        runCatching { setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "") }
      }
    val transformer = tf.newTransformer()
    transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8")
    val writer = StringWriter()
    transformer.transform(DOMSource(doc), StreamResult(writer))
    return writer.toString()
  }

  // -------------------------------------------------------------------------
  // Guest / dumpsys gfxinfo / system parsers
  // -------------------------------------------------------------------------

  data class GfxInfo(
    val totalFrames: Int? = null,
    val jankyFrames: Int? = null,
    val jankPct: Double? = null,
    val p50Ms: Int? = null,
    val p90Ms: Int? = null,
    val p95Ms: Int? = null,
    val p99Ms: Int? = null,
  ) {
    fun toMap(): Map<String, Number> {
      val out = linkedMapOf<String, Number>()
      totalFrames?.let { out["total_frames"] = it }
      jankyFrames?.let { out["janky_frames"] = it }
      jankPct?.let { out["jank_pct"] = it }
      p50Ms?.let { out["p50_ms"] = it }
      p90Ms?.let { out["p90_ms"] = it }
      p95Ms?.let { out["p95_ms"] = it }
      p99Ms?.let { out["p99_ms"] = it }
      return out
    }
  }

  /** Parses `dumpsys gfxinfo <pkg>` summary lines. */
  fun parseGfxinfo(text: String): GfxInfo {
    val total = GFXINFO_TOTAL_RE.find(text)?.groupValues?.get(1)?.toIntOrNull()
    val jankMatch = GFXINFO_JANK_RE.find(text)
    val janky = jankMatch?.groupValues?.get(1)?.toIntOrNull()
    val jankPct = jankMatch?.groupValues?.get(2)?.toDoubleOrNull()
    fun percentile(pct: Int): Int? {
      val re = Regex("^\\s*${pct}th percentile:\\s*(\\d+)ms", RegexOption.MULTILINE)
      return re.find(text)?.groupValues?.get(1)?.toIntOrNull()
    }
    return GfxInfo(
      totalFrames = total,
      jankyFrames = janky,
      jankPct = jankPct,
      p50Ms = percentile(50),
      p90Ms = percentile(90),
      p95Ms = percentile(95),
      p99Ms = percentile(99),
    )
  }

  /** Returns `MemAvailable` from `/proc/meminfo` text in MB. */
  fun parseMeminfoAvailableMb(text: String): Double? {
    val m = MEMAVAILABLE_RE.find(text) ?: return null
    val kb = m.groupValues[1].toLongOrNull() ?: return null
    return kb / 1024.0
  }

  /** Parses `pidof <proc>` output into a list of positive PIDs. */
  fun parsePidof(text: String): List<Int> {
    return text.trim().split(Regex("\\s+")).mapNotNull { token ->
      token.toIntOrNull()?.takeIf { it > 0 }
    }
  }

  /** Returns the first PID from `pidof <proc>` output, or `null` if absent. */
  fun parsePidofFirst(text: String): Int? = parsePidof(text).firstOrNull()

  /**
   * Parses guest `ls /proc/<pid>/fd | wc -l` (or `PROBE_FAILED`) output. Returns `null` when
   * unavailable or `0` (e.g. unprivileged access), so a missing probe is never reported as `0`.
   */
  fun parseFdCount(text: String): Int? {
    val last = text.trim().lines().lastOrNull { it.isNotBlank() }?.trim() ?: return null
    val count = last.toIntOrNull() ?: return null
    return count.takeIf { it > 0 }
  }

  /** Parses toybox `df` output and returns available KB for [mount] (falling back to first row). */
  fun parseDfAvailableKb(text: String, mount: String = "/data"): Long? {
    val dataLines =
      text
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.lowercase().startsWith("filesystem") }
    var best: Long? = null
    for (line in dataLines) {
      val cols = line.split(Regex("\\s+"))
      if (cols.size < 4) continue
      val avail = cols[3].toLongOrNull() ?: continue
      if (cols.last() == mount) return avail
      if (best == null) best = avail
    }
    return best
  }

  // -------------------------------------------------------------------------
  // stat / permissions / logcat
  // -------------------------------------------------------------------------

  data class StatEntry(
    val user: String,
    val mode: Int,
    val type: String,
    val path: String,
  )

  /** Parses `stat -c '%U|%a|%F|%n'` lines. */
  fun parseStatLines(text: String): List<StatEntry> {
    val entries = mutableListOf<StatEntry>()
    for (line in text.lineSequence()) {
      val parts = line.trim().split("|", limit = 4)
      if (parts.size < 4 || !OCTAL_MODE_RE.matches(parts[1])) continue
      val mode = parts[1].toIntOrNull(8) ?: continue
      entries.add(StatEntry(user = parts[0], mode = mode, type = parts[2].trim(), path = parts[3]))
    }
    return entries
  }

  /** Returns descriptions of entries owned by [foreignUsers] that lack group+other rwx/rw perms. */
  fun insufficientAppPerms(
    entries: List<StatEntry>,
    foreignUsers: Set<String> = setOf("shell", "root"),
  ): List<String> {
    val problems = mutableListOf<String>()
    for (entry in entries) {
      if (entry.user !in foreignUsers) continue
      val mode = entry.mode and 0b111_111_111
      val needed = if ("directory" in entry.type) 0b000_111_111 else 0b000_110_110
      if ((mode and needed) != needed) {
        val pathLabel = entry.path.ifEmpty { "?" }
        problems.add("$pathLabel is ${entry.user} ${entry.mode.toString(8)} (${entry.type})")
      }
    }
    return problems
  }

  data class LogcatLine(
    val date: String,
    val time: String,
    val pid: String,
    val tid: String,
    val level: String,
    val tag: String,
    val msg: String,
  )

  /** Splits a threadtime logcat line into its fields (`null` if not a log line). */
  fun splitLogcatLine(line: String): LogcatLine? {
    val m = LOGCAT_LINE_RE.matchEntire(line.trimEnd('\r')) ?: return null
    return LogcatLine(
      date = m.groups["date"]!!.value,
      time = m.groups["time"]!!.value,
      pid = m.groups["pid"]!!.value,
      tid = m.groups["tid"]!!.value,
      level = m.groups["level"]!!.value,
      tag = m.groups["tag"]!!.value,
      msg = m.groups["msg"]!!.value,
    )
  }

  /** Checks whether [needle] occurs in [logcat], ignoring `adbd` command echoes. */
  fun logcatHasMarker(
    logcat: String,
    needle: String,
    tags: Collection<String>? = null,
  ): Boolean {
    val wanted = tags?.map { it.lowercase() }
    for (line in logcat.lineSequence()) {
      if (needle !in line || ADBD_ECHO_TEXT in line) continue
      val fields = splitLogcatLine(line)
      if (fields == null) {
        if (wanted == null) return true
        continue
      }
      val tag = fields.tag.trim()
      if (tag.equals("adbd", ignoreCase = true)) continue
      if (wanted != null && wanted.none { it in tag.lowercase() }) continue
      if (needle in fields.msg) return true
    }
    return false
  }

  // -------------------------------------------------------------------------
  // Metrics validation & perf_metrics.json builder
  // -------------------------------------------------------------------------

  /**
   * Validates a metric name/value pair for Tradefed `TestMetrics` and `perf_metrics.json`.
   *
   * `result_Info*` properties carry non-empty version/environment strings; every other `result_*`
   * property must be a finite number (`Long` or `Double`).
   */
  fun validateMetric(name: String, value: Any?): Any {
    require(name.startsWith(METRIC_PREFIX)) {
      "Metric name '$name' must start with '$METRIC_PREFIX'"
    }
    require(METRIC_NAME_RE.matches(name)) {
      "Metric name '$name' must be result_<CamelName> (alnum only)"
    }
    if (name.startsWith(INFO_PREFIX)) {
      val text = value?.toString()?.trim().orEmpty()
      require(text.isNotEmpty()) { "Info property '$name' must be a non-empty string" }
      return text
    }
    val number = toNumber(value)
    require(number != null && number.toDouble().isFinite()) {
      "Metric '$name' value $value is not a finite number"
    }
    return number
  }

  data class PerfMetricsDocument(
    val test: String,
    val platform: String,
    val hostBuild: String,
    val guestBuild: String,
    val metrics: Map<String, Any>,
    val info: Map<String, String> = emptyMap(),
    val durationS: Double? = null,
  )

  /** Builds a validated [PerfMetricsDocument] matching the `perf_metrics.json` dashboard schema. */
  fun buildMetricsDocument(
    test: String,
    platform: String,
    hostBuild: String,
    guestBuild: String,
    metrics: Map<String, Any?>,
    info: Map<String, String> = emptyMap(),
    durationS: Double? = null,
  ): PerfMetricsDocument {
    val validated = TreeMap<String, Any>()
    for ((name, value) in metrics) {
      validated[name] = validateMetric(name, value)
    }
    return PerfMetricsDocument(
      test = test,
      platform = platform,
      hostBuild = hostBuild,
      guestBuild = guestBuild,
      metrics = validated,
      info = TreeMap(info),
      durationS = durationS,
    )
  }

  private fun toJsonMap(doc: PerfMetricsDocument): Map<String, Any> {
    val map = linkedMapOf<String, Any>()
    map["test"] = doc.test
    map["platform"] = doc.platform
    map["host_build"] = doc.hostBuild
    map["guest_build"] = doc.guestBuild
    map["metrics"] = TreeMap(doc.metrics)
    if (doc.info.isNotEmpty()) {
      map["info"] = TreeMap(doc.info)
    }
    doc.durationS?.let { map["duration_s"] = it }
    return map
  }

  /** Serializes a single [PerfMetricsDocument] to `perf_metrics_<test>.json` format. */
  fun perfMetricsToJson(doc: PerfMetricsDocument): String {
    return gson.toJson(toJsonMap(doc))
  }

  /** Serializes a list of [PerfMetricsDocument]s to `perf_metrics.json` format. */
  fun perfMetricsListToJson(docs: List<PerfMetricsDocument>): String {
    return gson.toJson(docs.map { toJsonMap(it) })
  }

  /** Validates a parsed JSON object against the `perf_metrics.json` schema. */
  fun validateMetricsDocumentJson(jsonText: String): JsonObject {
    val root =
      runCatching { JsonParser.parseString(jsonText) }
        .getOrElse { throw IllegalArgumentException("Invalid perf_metrics JSON", it) }
    require(root.isJsonObject) { "perf metrics document must be a JSON object" }
    val obj = root.asJsonObject

    fun requireString(key: String) {
      val el: JsonElement? = obj.get(key)
      require(el != null && el.isJsonPrimitive && el.asJsonPrimitive.isString) {
        if (el == null) "perf metrics document is missing '$key'" else "perf metrics '$key' must be str"
      }
    }
    requireString("test")
    requireString("platform")
    requireString("host_build")
    requireString("guest_build")
    val metricsEl = obj.get("metrics")
    require(metricsEl != null && metricsEl.isJsonObject) {
      if (metricsEl == null) "perf metrics document is missing 'metrics'" else "perf metrics 'metrics' must be dict"
    }
    for ((k, v) in metricsEl.asJsonObject.entrySet()) {
      validateMetric(k, v)
    }
    return obj
  }

  // -------------------------------------------------------------------------
  // Misc stats & version info helpers
  // -------------------------------------------------------------------------

  /** Median of a list of numbers (`null` for an empty list). */
  fun median(values: List<Double>): Double? {
    if (values.isEmpty()) return null
    val ordered = values.sorted()
    val mid = ordered.size / 2
    return if (ordered.size % 2 == 1) {
      ordered[mid]
    } else {
      (ordered[mid - 1] + ordered[mid]) / 2.0
    }
  }

  data class EmulatorVersionInfo(val version: String, val buildId: String)

  /**
   * Reads the emulator version and build id from a running emulator's discovery ini
   * (`emulator.version` / `emulator.build`). Values are returned as the emulator wrote them,
   * except that the legacy emulator's trailing `.0` fourth version component is stripped so that
   * `37.4.1.0` and the new launcher's `37.4.1` share a series key. Missing or blank keys yield
   * empty strings.
   *
   * The build id is not necessarily numeric: local builds report `standalone-0` (legacy emulator,
   * the default `--sdk_build_number`) or `redacted` (new launcher, Bazel's unstamped
   * `BUILD_EMBED_LABEL`), and both are passed through unchanged.
   */
  fun emulatorVersionInfoFromDiscovery(discoveryIni: Map<String, String>): EmulatorVersionInfo {
    val rawVersion = discoveryIni["emulator.version"]?.trim().orEmpty()
    val version = EMU_LEGACY_VERSION_RE.matchEntire(rawVersion)?.groupValues?.get(1) ?: rawVersion
    val buildId = discoveryIni["emulator.build"]?.trim().orEmpty()
    return EmulatorVersionInfo(version = version, buildId = buildId)
  }

  fun parseGetprop(text: String): Map<String, String> {
    val props = linkedMapOf<String, String>()
    for (m in GETPROP_RE.findAll(text)) {
      props[m.groupValues[1]] = m.groupValues[2]
    }
    return props
  }

  fun guestInfoFromGetprop(text: String): Map<String, String> {
    val props = parseGetprop(text)
    val out = linkedMapOf<String, String>()
    for ((key, name) in GUEST_INFO_PROPS) {
      val v = props[key]
      if (!v.isNullOrEmpty()) {
        out[name] = v
      }
    }
    return out
  }

  fun parseGlesRenderer(dumpsysSurfaceflinger: String): String {
    return GLES_RENDERER_RE.find(dumpsysSurfaceflinger)?.groupValues?.get(1) ?: ""
  }

  /**
   * Parses the active guest renderer from `dumpsys SurfaceFlinger` output: returns the `GLES:`
   * renderer string when non-empty and not `"unknown"`, `"SkiaVK"` when `Vulkan device initialized`
   * is `1`/`true`, or `"unknown"` otherwise.
   */
  fun parseGuestRenderer(surfaceFlingerOut: String): String {
    val gles = parseGlesRenderer(surfaceFlingerOut).trim()
    if (gles.isNotEmpty() && !gles.equals("unknown", ignoreCase = true)) {
      return gles
    }
    if (VULKAN_INITIALIZED_RE.containsMatchIn(surfaceFlingerOut)) {
      return "SkiaVK"
    }
    return "unknown"
  }

  /**
   * Evaluates whether the guest system and GPU/GLES/Vulkan stack are healthy enough to run
   * graphics benchmarks.
   *
   * Returns `null` when healthy, or a semicolon-delimited reason string when `sys.boot_completed`
   * is not `1`, `system_server` is not running, or `SurfaceFlinger` reports neither a `GLES:`
   * renderer nor `Vulkan device initialized: 1` (SkiaVK RenderEngine). `ANGLE Display::initialize`
   * error counts are included only when the `SurfaceFlinger` renderer is missing.
   */
  fun evaluateGuestGpuHealth(
    bootCompleted: String,
    systemServerPidOut: String,
    surfaceFlingerGlesOut: String,
    angleInitErrorCountOut: String = "",
  ): String? {
    val reasons = mutableListOf<String>()
    if (bootCompleted.trim() != "1") {
      reasons.add("sys.boot_completed is not 1")
    }
    if (parsePidofFirst(systemServerPidOut) == null) {
      reasons.add("system_server not running")
    }
    if (parseGuestRenderer(surfaceFlingerGlesOut) == "unknown") {
      reasons.add("SurfaceFlinger reports no GLES renderer")
      val angleErrors =
        angleInitErrorCountOut.trim().lines().lastOrNull()?.trim()?.toIntOrNull() ?: 0
      if (angleErrors > 0) {
        reasons.add("ANGLE Display::initialize errors in logcat ($angleErrors)")
      }
    }
    return if (reasons.isEmpty()) null else reasons.joinToString("; ")
  }

  /**
   * Formats a single GPU card's [vendor] and [name] into `"<vendor> <name>"` only when [name] does
   * not already include the vendor token (avoiding `"NVIDIA NVIDIA ..."`). Filters out virtual
   * storage controller stubs matching `virtio\s+scsi` (e.g. `"Red Hat Virtio SCSI"`).
   */
  fun formatGpuCard(vendor: String?, name: String?): String {
    val cleanName = (name ?: "").trim().replace(Regex("\\s+"), " ")
    if (
      cleanName.isEmpty() ||
        cleanName.equals("unknown", ignoreCase = true) ||
        VIRTIO_SCSI_RE.containsMatchIn(cleanName) ||
        VIRTIO_SCSI_RE.containsMatchIn(vendor ?: "")
    ) {
      return ""
    }
    val cleanVendor =
      (vendor ?: "")
        .replace(AMD_VENDOR_RE, "AMD")
        .replace(VENDOR_NOISE_RE, " ")
        .replace(Regex("[,.;:]+"), " ")
        .trim()
        .replace(Regex("\\s+"), " ")
    if (
      cleanVendor.isEmpty() ||
        cleanVendor.equals("unknown", ignoreCase = true) ||
        cleanVendor.startsWith("0x", ignoreCase = true)
    ) {
      return cleanName
    }
    val vendorToken = cleanVendor.substringBefore(' ')
    if (
      cleanName.contains(cleanVendor, ignoreCase = true) ||
        (vendorToken.length >= 3 && cleanName.contains(vendorToken, ignoreCase = true))
    ) {
      return cleanName
    }
    return "$cleanVendor $cleanName"
  }

  /**
   * Normalizes a list of GPU names (trimming whitespace, collapsing duplicate leading vendor
   * prefixes like `"NVIDIA NVIDIA ..."`, de-duplicating, and sorting deterministically) into a
   * `"; "`-joined string (capped at 200 characters), or `"unknown"` when no valid GPU names are
   * present.
   */
  fun normalizeGpuNames(names: List<String>): String {
    val normalized =
      names
        .asSequence()
        .map { raw ->
          var cleaned = raw.trim().replace(Regex("\\s+"), " ")
          while (DUPLICATE_LEADING_WORD_RE.containsMatchIn(cleaned)) {
            cleaned = DUPLICATE_LEADING_WORD_RE.replace(cleaned, "\$1")
          }
          cleaned
        }
        .filter { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) }
        .toSortedSet()
    return if (normalized.isEmpty()) "unknown" else normalized.joinToString("; ").take(200)
  }

  /**
   * Walks [localRoot] (following symlinks) and returns all remote directory paths to create under
   * [remoteRoot] (inclusive of [remoteRoot] first, sorted parent-before-child and
   * lexicographically, using `/` separators). Broken symlinks or symlink loops propagate
   * `IOException`; callers in `PerfBenchmarkSupport` pass symlink-free or staged trees.
   */
  fun remoteDirsForTree(localRoot: Path, remoteRoot: String): List<String> {
    val cleanRemoteRoot = remoteRoot.trimEnd('/').ifEmpty { "/" }
    val relDirs = mutableSetOf<String>()
    Files.walkFileTree(
      localRoot,
      setOf(FileVisitOption.FOLLOW_LINKS),
      Int.MAX_VALUE,
      object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
          val rel = localRoot.relativize(dir)
          val relPosix =
            (0 until rel.nameCount)
              .map { rel.getName(it).toString() }
              .filter { it.isNotEmpty() }
              .joinToString("/")
          relDirs.add(relPosix)
          return FileVisitResult.CONTINUE
        }
      },
    )
    return relDirs
      .sortedWith(
        compareBy<String> { if (it.isEmpty()) 0 else it.count { ch -> ch == '/' } + 1 }.thenBy { it }
      )
      .map { rel ->
        if (rel.isEmpty()) {
          cleanRemoteRoot
        } else if (cleanRemoteRoot == "/") {
          "/$rel"
        } else {
          "$cleanRemoteRoot/$rel"
        }
      }
  }

  /**
   * Packs [dirs] into single-quoted `mkdir -p '...' '...'` shell commands where each command is at
   * most [maxLen] characters long (unless a single path exceeds [maxLen]).
   */
  fun chunkShellMkdirCommands(dirs: List<String>, maxLen: Int = 8000): List<String> {
    val unique = dirs.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    if (unique.isEmpty()) return emptyList()
    val prefix = "mkdir -p"
    val commands = mutableListOf<String>()
    val current = StringBuilder(prefix)
    for (dir in unique) {
      val quoted = "'" + dir.replace("'", "'\\''") + "'"
      if (current.length > prefix.length && current.length + 1 + quoted.length > maxLen) {
        commands.add(current.toString())
        current.setLength(0)
        current.append(prefix)
      }
      current.append(' ').append(quoted)
    }
    if (current.length > prefix.length) {
      commands.add(current.toString())
    }
    return commands
  }

  data class WebGlSample(val fps: Double?, val fish: Long?)

  /**
   * Parses a JSON sample returned by the WebGL Aquarium DevTools `eval`.
   *
   * On `webglsamples.org/aquarium`, `window.g_numFish` may be a 10-element preset array instead
   * of a scalar integer; non-numeric `fish` values safely resolve to `null` rather than throwing.
   */
  fun parseWebGlAquariumSample(jsonText: String): WebGlSample? {
    val trimmed = jsonText.trim()
    if (trimmed.isEmpty()) return null
    val parsed = runCatching { JsonParser.parseString(trimmed) }.getOrNull() ?: return null
    if (!parsed.isJsonObject) return null
    val obj = parsed.asJsonObject
    val fps = toNumber(obj.get("fps"))?.toDouble()?.takeIf { it.isFinite() && it > 0.0 }
    val fishEl = obj.get("fish")
    val fish =
      when {
        fishEl is JsonPrimitive && fishEl.isNumber -> fishEl.asLong
        fishEl is JsonPrimitive && fishEl.isString -> fishEl.asString.toLongOrNull()
        else -> null
      }
    return WebGlSample(fps = fps, fish = fish)
  }
}
