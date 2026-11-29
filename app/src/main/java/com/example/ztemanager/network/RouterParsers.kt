package com.example.ztemanager.network

import java.security.MessageDigest

/**
 * Pure, Android-free helpers extracted from [ZteRouterClient] so they can be
 * unit-tested on the JVM without a device or the Android framework.
 */

/** Result of normalizing a user-typed router address. */
internal data class NormalizedHost(
    /** Host only, without scheme, port or path (e.g. "192.168.1.1"). */
    val host: String,
    /** Full base URL, scheme + host[:port] (e.g. "http://192.168.1.1"). */
    val baseUrl: String,
    /** True when the user explicitly typed an https:// address. */
    val useHttps: Boolean
)

/**
 * Normalizes a router address typed by the user.
 *
 * Accepts things like "192.168.1.1", "http://192.168.1.1/", "192.168.1.254:8080"
 * or "https://192.168.1.1/login". Strips any scheme, path, query and fragment.
 * Returns null for empty or clearly invalid input (whitespace inside the host,
 * illegal characters, or a non-numeric / out-of-range port).
 */
internal fun normalizeHost(input: String): NormalizedHost? {
    var trimmed = input.trim()
    if (trimmed.isEmpty()) return null

    val useHttps = trimmed.startsWith("https://", ignoreCase = true)
    trimmed = when {
        trimmed.startsWith("http://", ignoreCase = true) -> trimmed.substring("http://".length)
        useHttps -> trimmed.substring("https://".length)
        else -> trimmed
    }

    val hostPort = trimmed
        .substringBefore("/")
        .substringBefore("?")
        .substringBefore("#")
        .trim()
    if (hostPort.isEmpty()) return null
    if (hostPort.any { it.isWhitespace() }) return null

    val host = hostPort.substringBefore(":")
    if (host.isEmpty()) return null
    // Only allow characters that can legally appear in an IPv4 address or hostname.
    if (!host.matches(Regex("""^[A-Za-z0-9._-]+$"""))) return null

    val portPart = hostPort.substringAfter(":", "")
    if (portPart.isNotEmpty()) {
        val port = portPart.toIntOrNull() ?: return null
        if (port !in 1..65535) return null
    }

    val scheme = if (useHttps) "https" else "http"
    return NormalizedHost(
        host = host,
        baseUrl = "$scheme://$hostPort",
        useHttps = useHttps
    )
}

/** Parses ZTE `Transfer_meaning('Key','Value')` pairs out of a .gch page. */
internal fun parseTransferMeaning(html: String): Map<String, String> {
    val result = mutableMapOf<String, String>()
    val pattern = Regex("""Transfer_meaning\(\s*['"]([^'"]+)['"]\s*,\s*['"]([^'"]*)['"]\s*\)""")
    pattern.findAll(html).forEach { match ->
        result[match.groupValues[1]] = match.groupValues[2]
    }
    return result
}

/** Extracts the `_SESSION_TOKEN` hidden value from a router page, if present. */
internal fun extractSessionToken(html: String): String? {
    val patterns = listOf(
        Regex("""_SESSION_TOKEN\s*=\s*["']([^"']+)["']"""),
        Regex("""session_token\s*=\s*["']([^"']+)["']"""),
        Regex("""name=["']_SESSION_TOKEN["'][^>]*value=["']([^"']+)["']""")
    )
    for (p in patterns) {
        p.find(html)?.groupValues?.get(1)?.let { return it }
    }
    return null
}

/** ZTE reports SNR / attenuation in tenths of a dB (e.g. "123" -> "12.3 dB"). */
internal fun formatTenths(raw: String?): String {
    val num = raw?.toDoubleOrNull() ?: return "--"
    return String.format(java.util.Locale.US, "%.1f dB", num / 10.0)
}

/**
 * Decodes ZTE's JavaScript hex escapes inside Transfer_meaning values.
 * The firmware writes special characters as \xHH (e.g. \x2d = "-",
 * \x20 = space, \x3a = ":") in host names and MAC addresses. Browsers
 * decode these automatically, a raw HTTP client must do it itself.
 */
internal fun decodeZteEscapes(input: String): String {
    if (!input.contains("\\x")) return input
    return Regex("""\\x([0-9A-Fa-f]{2})""").replace(input) { m ->
        m.groupValues[1].toInt(16).toChar().toString()
    }
}

/**
 * Parses every `<input>` field (hidden or not) of a router page into a
 * name -> value map. Attribute order does not matter. This matters because
 * on the ZXHN H108N V2.5 (WE/TEDATA firmware) the DSL noise margin and
 * attenuation live ONLY in hidden inputs of status_dsl_info_t.gch, e.g.
 * Upstream_noise_margin="105", Downstream_attenuation="155".
 */
internal fun parseHiddenInputs(html: String): Map<String, String> {
    val result = mutableMapOf<String, String>()
    val inputTag = Regex("""<input\b[^>]*>""", RegexOption.IGNORE_CASE)
    val nameAttr = Regex("""\bname\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    val valueAttr = Regex("""\bvalue\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)
    inputTag.findAll(html).forEach { tag ->
        val name = nameAttr.find(tag.value)?.groupValues?.get(1) ?: return@forEach
        val value = valueAttr.find(tag.value)?.groupValues?.get(1) ?: ""
        result[name] = decodeZteEscapes(value)
    }
    return result
}

/**
 * Finds "Up/Down" rate pairs printed as plain table text, e.g.
 * "2016/18431 kbps" (current) and "2204/22672 kbps" (attainable/max).
 * On this firmware the DSL rates are NOT in Transfer_meaning at all,
 * they are rendered directly into <td> cells in Up/Down order.
 * Returns pairs in document order as (upstream, downstream).
 */
internal fun parseRatePairs(html: String): List<Pair<String, String>> {
    val pattern = Regex("""(\d{2,7})\s*/\s*(\d{2,7})\s*(?:kbps|Kbps|KBPS)""")
    return pattern.findAll(html).map { it.groupValues[1] to it.groupValues[2] }.toList()
}

/**
 * Extracts label -> value rows from this firmware's status tables.
 *
 * The DSL status page renders its facts as table rows of the form
 * `<td class="tdleft">LABEL</td><td ...>VALUE</td>` (the value cell may
 * carry arbitrary attributes, and whitespace may sit between the cells).
 * Inner tags are stripped from both sides, `&nbsp;` is removed, HTML
 * entities are decoded, and both sides are trimmed. Labels keep their
 * exact spelling, e.g. "Link Status", "Modulation Type",
 * "CRC Errors (Up/Down)", "Actual Rate (Up/Down)".
 */
internal fun parseTableRows(html: String): Map<String, String> {
    val result = LinkedHashMap<String, String>()
    val rowPattern = Regex(
        """<td\b[^>]*\bclass\s*=\s*["'][^"']*\btdleft\b[^"']*["'][^>]*>(.*?)</td>\s*<td\b[^>]*>(.*?)</td>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    val tagPattern = Regex("""<[^>]*>""")
    fun clean(raw: String): String = decodeHtmlEntities(
        raw.replace(tagPattern, "")
            .replace(Regex("""&nbsp;""", RegexOption.IGNORE_CASE), "")
    ).trim()
    rowPattern.findAll(html).forEach { match ->
        val label = clean(match.groupValues[1])
        val value = clean(match.groupValues[2])
        if (label.isNotEmpty()) {
            result[label] = value
        }
    }
    return result
}

/**
 * Builds [DslStats] from a status_dsl_info_t.gch page using every source
 * this firmware family is known to use, in reliability order:
 * 1. Transfer_meaning keys (other ZTE firmwares)
 * 2. Hidden inputs (noise margin / attenuation on H108N V2.5 WE firmware)
 * 3. Plain "Up/Down kbps" table pairs (rates on H108N V2.5 WE firmware)
 * 4. Labelled status-table rows (link status / modulation / CRC errors)
 */
internal fun parseDslStats(html: String): DslStats {
    val tm = parseTransferMeaning(html).mapValues { decodeZteEscapes(it.value) }
    val hidden = parseHiddenInputs(html)
    val hiddenCi = hidden.mapKeys { it.key.lowercase() }
    fun hiddenVal(vararg names: String): String? =
        names.firstNotNullOfOrNull { hiddenCi[it.lowercase()] }?.takeIf { it.isNotBlank() }

    val pairs = parseRatePairs(html)
    val current = pairs.getOrNull(0)
    val maximum = pairs.getOrNull(1)

    val rows = parseTableRows(html)
    val raw = tm + hidden + rows
    return DslStats(
        status = rows["Link Status"] ?: tm["LinkStatus"] ?: "Connected",
        downRateKbps = tm["DownstreamCurrRate"] ?: current?.second ?: "--",
        upRateKbps = tm["UpstreamCurrRate"] ?: current?.first ?: "--",
        maxDownKbps = tm["DownstreamMaxRate"] ?: maximum?.second ?: "--",
        maxUpKbps = tm["UpstreamMaxRate"] ?: maximum?.first ?: "--",
        downSnrDb = formatTenths(
            tm["DownstreamNoiseMargin"] ?: hiddenVal("Downstream_noise_margin", "DownstreamNoiseMargin")
        ),
        upSnrDb = formatTenths(
            tm["UpstreamNoiseMargin"] ?: hiddenVal("Upstream_noise_margin", "UpstreamNoiseMargin")
        ),
        downAttnDb = formatTenths(
            tm["DownstreamAttenuation"] ?: hiddenVal("Downstream_attenuation", "DownstreamAttenuation")
        ),
        upAttnDb = formatTenths(
            tm["UpstreamAttenuation"] ?: hiddenVal("Upstream_attenuation", "UpstreamAttenuation")
        ),
        uptime = tm["UpTime"] ?: hiddenVal("UpTime") ?: "--",
        modulation = rows["Modulation Type"] ?: tm["ModulationType"] ?: "--",
        crcErrors = rows["CRC Errors (Up/Down)"] ?: "--",
        rawMap = raw
    )
}

/**
 * Decodes the HTML entities that appear in router form values
 * (&amp; &quot; &#39; &apos; &lt; &gt; and numeric &#NN; / &#xNN;).
 * &amp; is decoded last so already-escaped text is not decoded twice.
 */
internal fun decodeHtmlEntities(input: String): String {
    var out = input
    out = Regex("""&#x([0-9A-Fa-f]+);""").replace(out) { m ->
        m.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: m.value
    }
    out = Regex("""&#(\d+);""").replace(out) { m ->
        m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: m.value
    }
    out = out.replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
    out = out.replace("&amp;", "&")
    return out
}

/** Full value decoding for form field values: HTML entities + ZTE \xHH escapes. */
private fun decodeFieldValue(raw: String): String = decodeZteEscapes(decodeHtmlEntities(raw))

/** Reads one attribute (double-quoted, single-quoted or bare) from an HTML tag. */
private fun attrValue(tag: String, attr: String): String? {
    val m = Regex(
        """\b$attr\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""",
        RegexOption.IGNORE_CASE
    ).find(tag) ?: return null
    return m.groupValues[1].ifEmpty { m.groupValues[2].ifEmpty { m.groupValues[3] } }
        .takeIf { it.isNotEmpty() || m.groupValues[1].isNotEmpty() || m.groupValues[2].isNotEmpty() }
        ?: ""
}

/**
 * Returns the inner HTML of the `<form>` whose name attribute equals
 * [formName] (case-insensitive). Router pages carry three forms (fLogin,
 * flogout, fSubmit) and write operations must only ever use fSubmit's
 * fields, so this isolation matters. If no form with that name exists,
 * the whole page is returned as a fallback.
 */
internal fun extractFormBlock(html: String, formName: String = "fSubmit"): String {
    val formTag = Regex("""<form\b[^>]*>""", RegexOption.IGNORE_CASE)
    for (match in formTag.findAll(html)) {
        val name = attrValue(match.value, "name") ?: attrValue(match.value, "id") ?: continue
        if (!name.equals(formName, ignoreCase = true)) continue
        val start = match.range.last + 1
        val close = Regex("""</form\s*>""", RegexOption.IGNORE_CASE)
            .find(html, start)?.range?.first ?: html.length
        return html.substring(start, close)
    }
    return html
}

/**
 * Collects the submittable fields of one form (default fSubmit) exactly
 * the way a browser would send them:
 * - `<input>`: name/value; submit/button/image/file/reset are skipped;
 *   checkbox/radio are included ONLY when checked (default value "on").
 * - `<select>`: the option marked selected, or the first option.
 * - `<textarea>`: its text content.
 * Values are entity- and \xHH-decoded. Document order is preserved.
 */
internal fun parseFormFields(
    html: String,
    formName: String = "fSubmit"
): LinkedHashMap<String, String> {
    val block = extractFormBlock(html, formName)
    val found = mutableListOf<Triple<Int, String, String>>()

    val inputTag = Regex("""<input\b[^>]*>""", RegexOption.IGNORE_CASE)
    inputTag.findAll(block).forEach { tag ->
        val name = attrValue(tag.value, "name") ?: return@forEach
        val type = (attrValue(tag.value, "type") ?: "text").lowercase()
        if (type in setOf("submit", "button", "image", "file", "reset")) return@forEach
        if (type == "checkbox" || type == "radio") {
            val checked = Regex("""\bchecked\b""", RegexOption.IGNORE_CASE)
                .containsMatchIn(tag.value)
            if (!checked) return@forEach
            val value = attrValue(tag.value, "value") ?: "on"
            found.add(Triple(tag.range.first, name, decodeFieldValue(value)))
        } else {
            val value = attrValue(tag.value, "value") ?: ""
            found.add(Triple(tag.range.first, name, decodeFieldValue(value)))
        }
    }

    val selectBlock = Regex(
        """<select\b[^>]*>(.*?)</select\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    selectBlock.findAll(block).forEach { sel ->
        val openTag = sel.value.substringBefore(">")
        val name = attrValue(openTag, "name") ?: return@forEach
        val options = parseOptions(sel.groupValues[1])
        if (options.isEmpty()) return@forEach
        val chosen = options.firstOrNull { it.third } ?: options.first()
        found.add(Triple(sel.range.first, name, chosen.first))
    }

    val textArea = Regex(
        """<textarea\b[^>]*>(.*?)</textarea\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    textArea.findAll(block).forEach { ta ->
        val openTag = ta.value.substringBefore(">")
        val name = attrValue(openTag, "name") ?: return@forEach
        found.add(Triple(ta.range.first, name, decodeFieldValue(ta.groupValues[1])))
    }

    val result = LinkedHashMap<String, String>()
    found.sortedBy { it.first }.forEach { (_, name, value) -> result[name] = value }
    return result
}

/** Parses `<option>` elements: Triple(value, label, isSelected). */
private fun parseOptions(optionsHtml: String): List<Triple<String, String, Boolean>> {
    val optionTag = Regex(
        """<option\b([^>]*)>(.*?)</option\s*>|<option\b([^>]*?)/?>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    val result = mutableListOf<Triple<String, String, Boolean>>()
    optionTag.findAll(optionsHtml).forEach { opt ->
        val attrs = opt.groupValues[1].ifEmpty { opt.groupValues[3] }
        val labelRaw = opt.groupValues[2]
        val label = decodeFieldValue(
            labelRaw.replace(Regex("""<[^>]*>"""), "").trim()
        )
        val value = attrValue("<option$attrs>", "value") ?: label
        val selected = Regex("""\bselected\b""", RegexOption.IGNORE_CASE)
            .containsMatchIn(attrs)
        result.add(Triple(decodeFieldValue(value), label, selected))
    }
    return result
}

/**
 * Returns the real (value -> label) options of one `<select>` inside the
 * given form, so the UI can offer exactly what the router offers.
 * Empty list when the select does not exist.
 */
internal fun parseSelectOptions(
    html: String,
    formName: String,
    fieldName: String
): List<Pair<String, String>> {
    val block = extractFormBlock(html, formName)
    val selectBlock = Regex(
        """<select\b[^>]*>(.*?)</select\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    for (sel in selectBlock.findAll(block)) {
        val openTag = sel.value.substringBefore(">")
        val name = attrValue(openTag, "name") ?: continue
        if (!name.equals(fieldName, ignoreCase = true)) continue
        return parseOptions(sel.groupValues[1]).map { it.first to it.second }
    }
    return emptyList()
}

/**
 * Finds the first field name in [fields] that contains any of [patterns]
 * (case-insensitive). Lets callers locate e.g. the ESSID, Hide, Key or
 * TransPower field without hardcoding one exact firmware spelling.
 */
internal fun findField(fields: Map<String, String>, vararg patterns: String): String? {
    return fields.keys.firstOrNull { key ->
        patterns.any { key.contains(it, ignoreCase = true) }
    }
}

/**
 * Finds every MAC address in a page (colon or dash separated), normalized
 * to uppercase colon form, de-duplicated, in document order.
 */
internal fun parseMacAddresses(html: String): List<String> {
    val pattern = Regex(
        """\b(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}\b|\b(?:[0-9A-Fa-f]{2}-){5}[0-9A-Fa-f]{2}\b"""
    )
    val seen = LinkedHashSet<String>()
    pattern.findAll(html).forEach { m ->
        seen.add(m.value.replace('-', ':').uppercase())
    }
    return seen.toList()
}

/** Regex matching one `Transfer_meaning('Key','Value')` call. */
private val transferMeaningPattern =
    Regex("""Transfer_meaning\(\s*['"]([^'"]+)['"]\s*,\s*['"]([^'"]*)['"]\s*\)""")

/**
 * Returns ALL values printed for [key] via `Transfer_meaning` calls, in
 * document order, fully decoded (HTML entities + ZTE \xHH escapes).
 *
 * This matters on the ZXHN H108N V2.5: pages print each object twice —
 * first a template block with empty values, then the real instance block —
 * and multi-instance objects (MAC filter rules) print one value per rule.
 * Callers that need "the current value" take the LAST entry; callers that
 * need per-instance values (MAC rules) use the whole ordered list.
 */
internal fun parseTransferValues(html: String, key: String): List<String> {
    val result = mutableListOf<String>()
    transferMeaningPattern.findAll(html).forEach { match ->
        if (match.groupValues[1] == key) {
            result.add(decodeFieldValue(match.groupValues[2]))
        }
    }
    return result
}

/**
 * Parses the firmware "object" carried by one form (default `fSubmit`):
 * the form's `<input>` names (name attribute, falling back to id), each
 * with its effective value.
 *
 * On this firmware the raw `<input value="">` attributes are EMPTY — the
 * real values exist only in `Transfer_meaning` script calls, where each
 * key repeats (template block first, real values last). So the value of a
 * field is the LAST `Transfer_meaning` value for its key anywhere on the
 * page, decoded; only when the key never appears in a `Transfer_meaning`
 * call is the input's own `value` attribute used.
 *
 * Submit/button/image/file/reset inputs are skipped. Checkbox/radio
 * inputs are included with their `Transfer_meaning` value when present,
 * otherwise only when checked (default value "on"), mirroring the generic
 * form engine. Document order of the inputs is preserved, so posting the
 * resulting map back reproduces the firmware's own full-object POST.
 */
internal fun parseObjectFields(
    html: String,
    formName: String = "fSubmit"
): LinkedHashMap<String, String> {
    // Last Transfer_meaning value per key wins (template block is first,
    // the real instance block is last).
    val transferValues = HashMap<String, String>()
    transferMeaningPattern.findAll(html).forEach { match ->
        transferValues[match.groupValues[1]] = decodeFieldValue(match.groupValues[2])
    }

    val block = extractFormBlock(html, formName)
    val result = LinkedHashMap<String, String>()
    val inputTag = Regex("""<input\b[^>]*>""", RegexOption.IGNORE_CASE)
    inputTag.findAll(block).forEach { tag ->
        val key = attrValue(tag.value, "name") ?: attrValue(tag.value, "id")
            ?: return@forEach
        val type = (attrValue(tag.value, "type") ?: "text").lowercase()
        if (type in setOf("submit", "button", "image", "file", "reset")) return@forEach
        val transferValue = transferValues[key]
        if (type == "checkbox" || type == "radio") {
            when {
                transferValue != null -> result[key] = transferValue
                Regex("""\bchecked\b""", RegexOption.IGNORE_CASE)
                    .containsMatchIn(tag.value) ->
                    result[key] = decodeFieldValue(attrValue(tag.value, "value") ?: "on")
                // Unchecked and no Transfer_meaning value: not submitted.
            }
        } else {
            result[key] = transferValue
                ?: decodeFieldValue(attrValue(tag.value, "value") ?: "")
        }
    }
    return result
}

/**
 * Returns the option VALUES of the `<select>` whose id or name equals
 * [selectIdOrName] (case-insensitive), searching the WHOLE page.
 *
 * The WLAN pages render their visible controls (Frm_DataRates,
 * Frm_TxPower, Frm_BandWidth, Frm_Mode, ...) as static HTML/JS OUTSIDE
 * fSubmit; page JavaScript copies the chosen value into the hidden object
 * field before submitting. These static selects are therefore the only
 * source of the router's real option lists.
 */
internal fun parseStaticSelectOptions(html: String, selectIdOrName: String): List<String> {
    val selectBlock = Regex(
        """<select\b[^>]*>(.*?)</select\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    for (sel in selectBlock.findAll(html)) {
        val openTag = sel.value.substringBefore(">")
        val id = attrValue(openTag, "id")
        val name = attrValue(openTag, "name")
        if (id.equals(selectIdOrName, ignoreCase = true) ||
            name.equals(selectIdOrName, ignoreCase = true)
        ) {
            return parseOptions(sel.groupValues[1]).map { it.first }
        }
    }
    return emptyList()
}

/**
 * Expands the firmware's `ChannelsInUse` value (e.g. "1-13") into the
 * channel option list offered by the UI: "Auto" first, then each channel
 * number. Falls back to Auto + 1..13 when the value is missing or cannot
 * be parsed.
 */
internal fun expandChannelOptions(channelsInUse: String): List<String> {
    val range = Regex("""(\d+)\s*-\s*(\d+)""").find(channelsInUse)
    val channels: List<Int> = if (range != null) {
        // toIntOrNull: a malformed range with huge digits must not throw.
        val from = range.groupValues[1].toIntOrNull()
        val to = range.groupValues[2].toIntOrNull()
        if (from != null && to != null && from in 1..14 && to in from..14) (from..to).toList() else emptyList()
    } else {
        Regex("""\d+""").findAll(channelsInUse)
            .mapNotNull { it.value.toIntOrNull() }
            .filter { it in 1..14 }
            .distinct()
            .toList()
    }
    val numbers = channels.ifEmpty { (1..13).toList() }
    return listOf("Auto") + numbers.map { it.toString() }
}

/** Lowercase hex SHA-256 of [input], always encoded as UTF-8. */
internal fun sha256(input: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    return bytes.joinToString("") { "%02x".format(it) }
}
