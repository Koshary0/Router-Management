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
 * Builds [DslStats] from a status_dsl_info_t.gch page using every source
 * this firmware family is known to use, in reliability order:
 * 1. Transfer_meaning keys (other ZTE firmwares)
 * 2. Hidden inputs (noise margin / attenuation on H108N V2.5 WE firmware)
 * 3. Plain "Up/Down kbps" table pairs (rates on H108N V2.5 WE firmware)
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

    val raw = tm + hidden
    return DslStats(
        status = tm["LinkStatus"] ?: tm["ModulationType"] ?: "Connected",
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
        rawMap = raw
    )
}

/** Lowercase hex SHA-256 of [input], always encoded as UTF-8. */
internal fun sha256(input: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    return bytes.joinToString("") { "%02x".format(it) }
}
