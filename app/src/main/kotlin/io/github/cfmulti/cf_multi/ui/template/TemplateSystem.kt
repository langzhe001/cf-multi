package io.github.cfmulti.cf_multi.ui.template

import io.github.cfmulti.cf_multi.core.KvStore
import io.github.cfmulti.cf_multi.core.MiniJson
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import java.net.URL

/**
 * WordPress-style swappable UI templates: pure HTML+CSS, ZERO JavaScript.
 *
 * Trust model (see docs/template-system.md): a template is UNTRUSTED input
 * even when the user pasted its URL — it may come from a third-party theme
 * gallery. Therefore rendering never trusts the source:
 *
 *  1. [TemplateSanitizer] re-emits the document from an allowlist of tags,
 *     attributes and CSS properties. Anything not allowlisted is stripped,
 *     never passed through. There is no code path that copies raw template
 *     markup into the output.
 *  2. `{{key}}` placeholders are filled from a fixed allowlist of local
 *     display values ([TemplateData.ALLOWED_KEYS]) with HTML escaping, in
 *     text nodes only. Tokens, cookies, file paths and native bridges have
 *     no key and can never be referenced.
 *  3. The result is shown in an isolated WebView (TemplateWebView.kt) with
 *     JavaScript off, file/content access off, no JS bridge, and all
 *     navigation blocked, plus a `default-src 'none'` CSP in the document.
 *  4. Fetching is https-only with a size cap; an optional SHA-256 pin and
 *     optional Ed25519 signature are verified when supplied, and any
 *     mismatch rejects the candidate. A candidate must be previewed and
 *     explicitly enabled ([TemplateManager]); every failure falls back to
 *     [BUILTIN_TEMPLATE].
 *
 * This file is pure JVM (no Android imports) so the sanitizer, fetch
 * validation, store and state machine are unit-testable off-device.
 */

object TemplateLimits {
    /** Hard cap on template source, bytes (UTF-8). */
    const val MAX_SOURCE_BYTES = 256 * 1024
    /** Cap on a single substituted data value, chars. */
    const val MAX_VALUE_CHARS = 512
    /** Cap on sanitized CSS kept, chars. */
    const val MAX_CSS_CHARS = 128 * 1024
    const val FETCH_CONNECT_TIMEOUT_MS = 5_000
    const val FETCH_READ_TIMEOUT_MS = 10_000
    const val MAX_REDIRECTS = 3
    // DoS caps: exceeding any of these strips/truncates with a report
    // entry (TemplateReport.limits), never crashes. Source is already
    // byte-capped; these bound node/attr/CSS fan-out inside that budget.
    const val MAX_NODES = 5_000
    const val MAX_DEPTH = 64
    const val MAX_ATTRS_PER_TAG = 32
    const val MAX_ATTR_VALUE_CHARS = 2_048
    const val MAX_STYLE_ATTR_CHARS = 16 * 1024
    const val MAX_DATA_IMAGE_CHARS = 128 * 1024
    const val MAX_TEXT_CHARS = 128 * 1024
    const val MAX_PLACEHOLDERS = 512
    const val MAX_CSS_RULES = 512
    const val MAX_CSS_DECLARATIONS = 1_024
    const val MAX_SELECTOR_CHARS = 512
    const val MAX_CSS_NESTING = 4
}

/** Built-in fallback. Always available, always renders, no network. */
const val BUILTIN_TEMPLATE_ID = "builtin"
const val BUILTIN_TEMPLATE: String =
    "<style>body{font-family:sans-serif;margin:16px;color:#1e232e}" +
        ".card{border:1px solid #d8deea;border-radius:12px;padding:16px}" +
        ".note{font-size:18px;font-weight:600}.sub{color:#5a6478;font-size:13px}</style>" +
        "<div class=\"card\"><div class=\"note\">{{note}}</div>" +
        "<div class=\"sub\">{{email}}</div><div class=\"sub\">{{cfId}}</div>" +
        "<div class=\"sub\">Workers {{workersUsed}} / {{workersLimit}}</div></div>"

/**
 * Local display data a template may reference. The allowlist is the whole
 * contract: account note / email / Cloudflare account id and quota numbers.
 * There is deliberately NO key for tokens, cookies, passwords, file paths,
 * device info or any native bridge — a template asking for `{{token}}`
 * gets an empty string and a report entry, never a value.
 */
class TemplateData private constructor(val values: Map<String, String>) {
    companion object {
        val TEXT_KEYS = setOf("note", "email", "cfId")
        val NUMBER_KEYS = setOf(
            "workersUsed", "workersLimit", "kvReadsUsed", "kvReadsLimit",
            "kvWritesUsed", "kvWritesLimit", "d1RowsRead", "d1RowsWritten",
            "r2BytesUsed", "storageBytesUsed", "quotaPercent",
        )
        val ALLOWED_KEYS: Set<String> = TEXT_KEYS + NUMBER_KEYS

        /**
         * Build from a caller map, dropping anything not allowlisted.
         * Number keys must be plain numbers (optional decimal / percent),
         * otherwise dropped — a quota field can never smuggle markup text.
         * Returns data + the list of dropped keys for reporting.
         */
        fun from(raw: Map<String, String>): Pair<TemplateData, List<String>> {
            val kept = LinkedHashMap<String, String>()
            val dropped = mutableListOf<String>()
            for ((k, v) in raw) {
                when {
                    k !in ALLOWED_KEYS -> dropped += k
                    k in NUMBER_KEYS && !NUMBER_PATTERN.matches(v.trim()) -> dropped += k
                    else -> kept[k] = v.take(TemplateLimits.MAX_VALUE_CHARS)
                }
            }
            return TemplateData(kept) to dropped
        }

        private val NUMBER_PATTERN = Regex("^-?\\d{1,15}(\\.\\d{1,4})?%?$")
    }
}

/** What the sanitizer/renderer stripped or refused. Shown at preview. */
data class TemplateReport(
    val strippedTags: List<String> = emptyList(),
    val strippedAttrs: List<String> = emptyList(),
    val strippedCss: List<String> = emptyList(),
    val unknownPlaceholders: List<String> = emptyList(),
    val droppedDataKeys: List<String> = emptyList(),
    /** DoS caps hit while rendering ("limit:depth" etc). Content past a
     *  cap was stripped/truncated, not rendered. */
    val limits: List<String> = emptyList(),
) {
    val isClean: Boolean
        get() = strippedTags.isEmpty() && strippedAttrs.isEmpty() &&
            strippedCss.isEmpty() && unknownPlaceholders.isEmpty() &&
            limits.isEmpty()
}

data class RenderedTemplate(val html: String, val report: TemplateReport)

/**
 * Allowlist HTML sanitizer + placeholder filler.
 *
 * Decisions (documented in docs/template-system.md):
 *  - `<style>` is the ONLY raw-text element kept, and only after its CSS
 *    passes [CssSanitizer]; all style blocks merge into one emitted block.
 *  - `<link>`, `<meta>`, `<base>`, `<title>`, `<head>`, `<html>`, `<body>`
 *    are dropped as tags (children of html/body/head are still walked, so
 *    a full document template works); the emitted document supplies its
 *    own head + CSP. Meta-refresh is therefore impossible.
 *  - `<a href>` survives only for https:// and #fragment, and navigation
 *    is blocked in the WebView anyway; it is decoration, not a door.
 *  - `<img src>` survives only as data:image/(png|jpeg|gif|webp). Remote
 *    images are banned: they are a tracking / data-exfiltration channel
 *    (placeholder values could be encoded into a URL) and templates must
 *    render offline-deterministically.
 *  - Placeholders substitute in TEXT nodes only, never inside attribute
 *    values, so a value can never break out into an attribute or URL.
 */
object TemplateSanitizer {

    private val ALLOWED_TAGS = setOf(
        "div", "span", "p", "section", "article", "header", "footer", "main",
        "h1", "h2", "h3", "h4", "h5", "h6", "ul", "ol", "li", "dl", "dt", "dd",
        "table", "thead", "tbody", "tfoot", "tr", "td", "th", "caption",
        "strong", "em", "b", "i", "u", "s", "small", "sub", "sup", "code",
        "pre", "blockquote", "br", "hr", "a", "img", "figure", "figcaption",
        "progress", "meter", "details", "summary",
    )
    private val VOID_TAGS = setOf("br", "hr", "img")

    /** Elements dropped WITH their subtree (raw-text / active content). */
    private val DROP_SUBTREE = setOf(
        "script", "iframe", "object", "embed", "applet", "frame", "frameset",
        "noscript", "template", "svg", "math", "video", "audio", "source",
        "track", "canvas", "map", "area", "form", "input", "button",
        "select", "textarea", "label", "fieldset", "legend", "datalist",
        "output", "keygen", "menu", "dialog", "portal", "slot",
        "xmp", "noembed", "noframes", "plaintext",
    )

    /** Wrapper tags dropped but children kept (full-document templates). */
    private val UNWRAP_TAGS = setOf("html", "head", "body", "title", "base", "meta", "link")

    private val GLOBAL_ATTRS = setOf("class", "id", "title", "lang", "dir")
    private val TAG_ATTRS = mapOf(
        "a" to setOf("href"),
        "img" to setOf("src", "alt", "width", "height"),
        "td" to setOf("colspan", "rowspan"),
        "th" to setOf("colspan", "rowspan", "scope"),
        "progress" to setOf("value", "max"),
        "meter" to setOf("value", "min", "max", "low", "high", "optimum"),
        "ol" to setOf("start", "reversed"),
        "li" to setOf("value"),
        "details" to setOf("open"),
    )
    private val NUMERIC_ATTRS = setOf(
        "width", "height", "colspan", "rowspan", "value", "max", "min",
        "low", "high", "optimum", "start",
    )

    private val PLACEHOLDER = Regex("\\{\\{\\s*([A-Za-z][A-Za-z0-9_]{0,63})\\s*\\}\\}")
    private val DATA_IMAGE = Regex(
        "^data:image/(png|jpeg|gif|webp);base64,[A-Za-z0-9+/]+={0,2}$",
        RegexOption.IGNORE_CASE,
    )

    fun render(source: String, data: TemplateData): RenderedTemplate {
        require(source.toByteArray(Charsets.UTF_8).size <= TemplateLimits.MAX_SOURCE_BYTES) {
            "template exceeds ${TemplateLimits.MAX_SOURCE_BYTES} bytes"
        }
        val strippedTags = linkedSetOf<String>()
        val strippedAttrs = linkedSetOf<String>()
        val strippedCss = linkedSetOf<String>()
        val unknownPlaceholders = linkedSetOf<String>()
        val limits = linkedSetOf<String>()
        val cssBlocks = mutableListOf<String>()
        var nodeCount = 0
        var textChars = 0
        var placeholderCount = 0
        // Opens suppressed by the depth cap, so their closers do not
        // prematurely close a same-named ancestor that was emitted.
        val suppressed = ArrayDeque<String>()
        val body = StringBuilder()

        var i = 0
        val n = source.length
        // Stack of open emitted tags so output is always well-nested even
        // when the template is not; mismatched closers are ignored.
        val open = ArrayDeque<String>()
        var dropDepth = 0 // >0 inside a DROP_SUBTREE element
        var dropTag: String? = null

        fun emitText(raw: String) {
            if (dropDepth > 0) return
            if (++nodeCount > TemplateLimits.MAX_NODES) {
                limits += "limit:nodes"
                return
            }
            fun appendPlain(plain: String) {
                val clean = stripControls(plain)
                val room = TemplateLimits.MAX_TEXT_CHARS - textChars
                if (room <= 0) {
                    if (clean.isNotEmpty()) limits += "limit:text"
                    return
                }
                val kept = if (clean.length > room) {
                    limits += "limit:text"
                    clean.take(room)
                } else clean
                textChars += kept.length
                body.append(escapeText(kept))
            }
            // Placeholders substitute on the RAW text, then everything is
            // escaped in one pass — a value containing {{..}} or markup is
            // inert text, never re-scanned.
            var last = 0
            for (m in PLACEHOLDER.findAll(raw)) {
                appendPlain(decodeEntities(raw.substring(last, m.range.first)))
                val key = m.groupValues[1]
                val value = data.values[key]
                if (++placeholderCount > TemplateLimits.MAX_PLACEHOLDERS) {
                    limits += "limit:placeholders"
                    appendPlain(m.value) // literal, never substituted
                } else if (key in TemplateData.ALLOWED_KEYS && value != null) {
                    // Single pass: value is escaped as-is, never re-scanned
                    // for {{..}} or markup (second-injection proof).
                    appendPlain(value)
                } else {
                    if (key !in TemplateData.ALLOWED_KEYS) unknownPlaceholders += key
                    // Allowlisted but absent -> empty, not an error.
                }
                last = m.range.last + 1
            }
            appendPlain(decodeEntities(raw.substring(last)))
        }

        while (i < n) {
            if (nodeCount > TemplateLimits.MAX_NODES) {
                limits += "limit:nodes"
                break
            }
            val lt = source.indexOf('<', i)
            if (lt < 0) {
                emitText(source.substring(i))
                break
            }
            if (lt > i) emitText(source.substring(i, lt))

            // Comments, doctype, CDATA, processing instructions: dropped.
            when {
                source.startsWith("<!--", lt) -> {
                    val end = source.indexOf("-->", lt + 4)
                    i = if (end < 0) n else end + 3
                    continue
                }
                source.startsWith("<!", lt) || source.startsWith("<?", lt) -> {
                    val end = source.indexOf('>', lt + 2)
                    i = if (end < 0) n else end + 1
                    continue
                }
            }

            val tagEnd = findTagEnd(source, lt)
            if (tagEnd < 0) { // lone '<' at EOF: literal text
                emitText(source.substring(lt))
                break
            }
            val inside = source.substring(lt + 1, tagEnd)
            i = tagEnd + 1
            nodeCount++
            val closing = inside.startsWith("/")
            val selfClosing = inside.trimEnd().endsWith("/")
            val nameMatch = TAG_NAME.find(inside.removePrefix("/").trimStart())
            if (nameMatch == null) { // "< 3" etc: literal text
                emitText(source.substring(lt, tagEnd + 1))
                continue
            }
            val tag = nameMatch.value.lowercase()
            val attrText = inside.removePrefix("/").trimStart()
                .substring(nameMatch.value.length)
                .removeSuffix("/")

            if (dropDepth > 0) {
                if (tag == dropTag && !closing && !selfClosing) dropDepth++
                if (tag == dropTag && closing) {
                    dropDepth--
                    if (dropDepth == 0) dropTag = null
                }
                continue
            }

            when {
                tag == "style" && !closing -> {
                    // Raw-text: CSS runs to the matching </style>.
                    val closeIdx = indexOfIgnoreCase(source, "</style", i)
                    val css = if (closeIdx < 0) source.substring(i) else source.substring(i, closeIdx)
                    val (clean, dropped) = CssSanitizer.sanitize(css)
                    strippedCss += dropped
                    if (clean.isNotBlank()) cssBlocks += clean
                    i = if (closeIdx < 0) n else {
                        val gt = source.indexOf('>', closeIdx)
                        if (gt < 0) n else gt + 1
                    }
                }
                tag in DROP_SUBTREE -> {
                    strippedTags += tag.take(32)
                    if (!closing && !selfClosing && tag !in VOID_LIKE) {
                        dropDepth = 1
                        dropTag = tag
                    }
                }
                tag in UNWRAP_TAGS -> strippedTags += tag.take(32)
                tag !in ALLOWED_TAGS -> strippedTags += tag.take(32) // unwrap unknown
                closing -> {
                    if (suppressed.isNotEmpty() && suppressed.last() == tag) {
                        suppressed.removeLast()
                    } else if (tag in open) {
                        while (open.isNotEmpty()) {
                            val t = open.removeLast()
                            body.append("</").append(t).append('>')
                            if (t == tag) break
                        }
                    }
                }
                else -> {
                    if (tag !in VOID_TAGS && !selfClosing &&
                        open.size >= TemplateLimits.MAX_DEPTH
                    ) {
                        limits += "limit:depth"
                        suppressed.addLast(tag)
                        continue
                    }
                    val (attrs, attrsTruncated) = parseAttrs(attrText)
                    if (attrsTruncated) limits += "limit:attrs"
                    val kept = StringBuilder()
                    val allowed = GLOBAL_ATTRS + (TAG_ATTRS[tag] ?: emptySet()) + "style"
                    val seenAttrs = mutableSetOf<String>()
                    for ((name, value) in attrs) {
                        val lname = name.lowercase()
                        val rname = reportAttrName(lname)
                        // Duplicate attributes: browsers honor the first;
                        // emitting both would let the second ride along.
                        if (!seenAttrs.add(lname)) {
                            strippedAttrs += "$tag.$rname(duplicate)"
                            continue
                        }
                        // Event handlers, srcdoc, formaction, xlink:href,
                        // xmlns, data-* : none are allowlisted, all strip.
                        if (lname !in allowed || lname.startsWith("on")) {
                            strippedAttrs += "$tag.$rname"
                            continue
                        }
                        val valueCap = when (lname) {
                            "src" -> TemplateLimits.MAX_DATA_IMAGE_CHARS
                            "style" -> TemplateLimits.MAX_STYLE_ATTR_CHARS
                            else -> TemplateLimits.MAX_ATTR_VALUE_CHARS
                        }
                        if (value.length > valueCap) {
                            limits += if (lname == "src") "limit:data-image"
                            else "limit:attr-value"
                            strippedAttrs += "$tag.$rname(oversize)"
                            continue
                        }
                        val decoded = stripControls(decodeEntities(value))
                        if (value.contains("{{") || decoded.contains("{{")) {
                            // Placeholders never substitute inside attributes,
                            // including entity-encoded braces (&#123;&#123;).
                            strippedAttrs += "$tag.$rname(placeholder)"
                            continue
                        }
                        when {
                            lname == "style" -> {
                                val (clean, dropped) = CssSanitizer.sanitizeDeclarations(decoded)
                                strippedCss += dropped
                                if (clean.isNotBlank()) {
                                    kept.append(" style=\"").append(escapeAttr(clean)).append('"')
                                }
                            }
                            lname == "href" -> {
                                val href = sanitizeHref(decoded)
                                if (href == null) strippedAttrs += "a.href"
                                else kept.append(" href=\"").append(escapeAttr(href))
                                    .append("\" rel=\"noopener noreferrer\"")
                            }
                            lname == "src" -> {
                                if (DATA_IMAGE.matches(decoded.trim())) {
                                    kept.append(" src=\"").append(escapeAttr(decoded.trim())).append('"')
                                } else strippedAttrs += "img.src"
                            }
                            lname in NUMERIC_ATTRS -> {
                                if (NUMERIC_VALUE.matches(decoded.trim())) {
                                    kept.append(' ').append(lname).append("=\"")
                                        .append(decoded.trim()).append('"')
                                } else strippedAttrs += "$tag.$rname"
                            }
                            lname == "open" || lname == "reversed" ->
                                kept.append(' ').append(lname)
                            lname == "dir" -> {
                                val v = decoded.trim().lowercase()
                                if (v == "ltr" || v == "rtl" || v == "auto") {
                                    kept.append(" dir=\"").append(v).append('"')
                                } else strippedAttrs += "$tag.dir"
                            }
                            else -> kept.append(' ').append(lname).append("=\"")
                                .append(escapeAttr(decoded)).append('"')
                        }
                    }
                    body.append('<').append(tag).append(kept).append('>')
                    if (tag in VOID_TAGS) {
                        // void: no closer emitted
                    } else if (selfClosing) {
                        body.append("</").append(tag).append('>')
                    } else {
                        open.addLast(tag)
                    }
                }
            }
        }
        while (open.isNotEmpty()) body.append("</").append(open.removeLast()).append('>')

        val joinedCss = cssBlocks.joinToString("\n")
        if (joinedCss.length > TemplateLimits.MAX_CSS_CHARS) limits += "limit:css-size"
        val css = joinedCss.take(TemplateLimits.MAX_CSS_CHARS)
        val html = buildString {
            append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
            append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
            // Defense in depth under the sanitizer + JS-off WebView.
            append(
                "<meta http-equiv=\"Content-Security-Policy\" content=\"" +
                    "default-src 'none'; img-src data:; style-src 'unsafe-inline'; " +
                    "base-uri 'none'; form-action 'none'\">",
            )
            if (css.isNotBlank()) append("<style>").append(css).append("</style>")
            append("</head><body>").append(body).append("</body></html>")
        }
        return RenderedTemplate(
            html,
            TemplateReport(
                strippedTags.toList(), strippedAttrs.toList(),
                strippedCss.toList(), unknownPlaceholders.toList(),
                limits = limits.toList(),
            ),
        )
    }

    private val VOID_LIKE = setOf("embed", "input", "source", "track", "area", "keygen")
    private val TAG_NAME = Regex("^[A-Za-z][A-Za-z0-9-]*")
    private val NUMERIC_VALUE = Regex("^-?\\d{1,10}(\\.\\d{1,4})?%?$")

    /** Index of the '>' ending a tag, honoring quoted attribute values. */
    private fun findTagEnd(s: String, lt: Int): Int {
        var quote: Char? = null
        var j = lt + 1
        while (j < s.length) {
            val c = s[j]
            when {
                quote != null -> if (c == quote) quote = null
                c == '"' || c == '\'' -> quote = c
                c == '>' -> return j
                c == '<' -> return -1 // malformed; treat '<' as text start
            }
            j++
        }
        return -1
    }

    /** Parse at most [TemplateLimits.MAX_ATTRS_PER_TAG] attrs; second
     *  return value flags truncation (rest of the tag is ignored). */
    private fun parseAttrs(text: String): Pair<List<Pair<String, String>>, Boolean> {
        val out = mutableListOf<Pair<String, String>>()
        var j = 0
        while (j < text.length) {
            while (j < text.length && (text[j].isWhitespace() || text[j] == '/')) j++
            if (j >= text.length) break
            val nameStart = j
            while (j < text.length && !text[j].isWhitespace() &&
                text[j] != '=' && text[j] != '/' && text[j] != '>'
            ) j++
            if (j == nameStart) { j++; continue }
            val name = text.substring(nameStart, j)
            while (j < text.length && text[j].isWhitespace()) j++
            var value = ""
            if (j < text.length && text[j] == '=') {
                j++
                while (j < text.length && text[j].isWhitespace()) j++
                if (j < text.length && (text[j] == '"' || text[j] == '\'')) {
                    val q = text[j++]
                    val vs = j
                    while (j < text.length && text[j] != q) j++
                    value = text.substring(vs, j)
                    if (j < text.length) j++
                } else {
                    val vs = j
                    while (j < text.length && !text[j].isWhitespace() && text[j] != '>') j++
                    value = text.substring(vs, j)
                }
            }
            if (out.size >= TemplateLimits.MAX_ATTRS_PER_TAG) return out to true
            out += name to value
        }
        return out to false
    }

    /** Report-safe attr name: bounded, no attacker-chosen free text. */
    private fun reportAttrName(name: String): String =
        name.take(32).map { c ->
            if (c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_' || c == ':') c else '?'
        }.joinToString("")

    /** Strip NUL/C0 (except tab/LF/CR), DEL, C1, BOM and bidi controls.
     *  Applied to every emitted text/attr value even if the source never
     *  went through validateBody (defense in depth). */
    fun stripControls(s: String): String {
        if (s.none { it.code < 0x20 || it.code in 0x7f..0x9f ||
                it.code == 0xfeff || it.code in 0x202a..0x202e ||
                it.code in 0x2066..0x2069 }) return s
        return s.filter { c ->
            c == '\t' || c == '\n' || c == '\r' ||
                (c.code >= 0x20 && c.code !in 0x7f..0x9f && c.code != 0xfeff &&
                    c.code !in 0x202a..0x202e && c.code !in 0x2066..0x2069)
        }
    }

    /** https:// and #fragment only; scheme checked after entity decode +
     *  control/whitespace stripping so `java&#115;cript:` cannot slip by. */
    private fun sanitizeHref(raw: String): String? {
        val v = raw.trim()
        if (v.startsWith("#")) {
            return if (v.none { it.isWhitespace() || it.code < 0x20 }) v else null
        }
        val compact = v.filter { it.code > 0x20 && it.code != 0x7f }
        val lower = compact.lowercase()
        if (!lower.startsWith("https://")) return null
        val uri = try { URI(compact) } catch (e: Exception) { return null }
        if (uri.scheme?.lowercase() != "https" || uri.host.isNullOrBlank()) return null
        // Same gate as template fetch URLs: no embedded credentials, no
        // fragment, no private/loopback/local host — even though the
        // WebView blocks navigation, a kept href must be a clean https URL.
        if (TemplateFetcher.validateHttpsUrl(compact) != null) return null
        return compact
    }

    private fun indexOfIgnoreCase(s: String, needle: String, from: Int): Int {
        var j = from
        while (j + needle.length <= s.length) {
            if (s.regionMatches(j, needle, 0, needle.length, ignoreCase = true)) return j
            j++
        }
        return -1
    }

    fun escapeText(s: String): String = buildString(s.length) {
        for (c in s) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            else -> append(c)
        }
    }

    fun escapeAttr(s: String): String = buildString(s.length) {
        for (c in s) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(c)
        }
    }

    private val NAMED_ENTITIES = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"",
        "apos" to "'", "nbsp" to "\u00a0", "colon" to ":", "sol" to "/",
        "Tab" to "\t", "NewLine" to "\n", "semi" to ";", "comma" to ",",
        "period" to ".", "quest" to "?", "commat" to "@", "percnt" to "%",
        "num" to "#", "dollar" to "$", "ast" to "*", "plus" to "+",
        "equals" to "=", "lpar" to "(", "rpar" to ")", "lsqb" to "[",
        "rsqb" to "]", "lcub" to "{", "rcub" to "}", "verbar" to "|",
        "bsol" to "\\", "Hat" to "^", "grave" to "`", "lowbar" to "_",
        "excl" to "!", "hyphen" to "-", "ndash" to "\u2013",
        "mdash" to "\u2014", "hellip" to "\u2026", "copy" to "\u00a9",
        "reg" to "\u00ae", "trade" to "\u2122", "deg" to "\u00b0",
        "middot" to "\u00b7", "laquo" to "\u00ab", "raquo" to "\u00bb",
        "times" to "\u00d7", "divide" to "\u00f7", "minus" to "\u2212",
        "check" to "\u2713", "cross" to "\u2717", "star" to "\u2605",
        "hearts" to "\u2665", "larr" to "\u2190", "rarr" to "\u2192",
        "uarr" to "\u2191", "darr" to "\u2193",
    )

    /** Named entities HTML parsers also decode WITHOUT a semicolon
     *  (legacy set). Decoded here so checks see what the browser sees;
     *  output is re-escaped, so this can only fail closed. */
    private val LEGACY_ENTITIES = setOf(
        "amp", "lt", "gt", "quot", "nbsp", "copy", "reg", "deg",
        "middot", "laquo", "raquo", "times", "divide",
    )

    /**
     * Decode named/numeric entities ONCE so checks see what the browser
     * sees. Covers semicolon-less numeric refs (&#115, &#x73 — browsers
     * consume them), uppercase hex (&#X53;), leading zeros, and maps
     * NUL / surrogates / out-of-range codepoints to U+FFFD like browsers
     * do, instead of passing the raw entity through. Double-encoded
     * input (&amp;#115;) decodes to the literal text &#115; and is
     * re-escaped on emit — never decoded twice. Unknown entities pass
     * through and are re-escaped on emit. The ';' search is bounded so
     * a flood of '&' cannot force quadratic scanning.
     */
    fun decodeEntities(s: String): String {
        if (!s.contains('&')) return s
        val out = StringBuilder(s.length)
        var j = 0
        while (j < s.length) {
            val amp = s.indexOf('&', j)
            if (amp < 0) { out.append(s, j, s.length); break }
            out.append(s, j, amp)
            val parsed = parseEntity(s, amp)
            if (parsed == null) {
                out.append('&')
                j = amp + 1
            } else {
                out.append(parsed.first)
                j = parsed.second
            }
        }
        return out.toString()
    }

    /** Entity at [amp] -> decoded text + index just past it, or null. */
    private fun parseEntity(s: String, amp: Int): Pair<String, Int>? {
        val start = amp + 1
        if (start >= s.length) return null
        if (s[start] == '#') {
            var k = start + 1
            val hex = k < s.length && (s[k] == 'x' || s[k] == 'X')
            if (hex) k++
            val digitsStart = k
            var value = 0L
            var overflow = false
            while (k < s.length && k - digitsStart < 16 &&
                (if (hex) s[k] in '0'..'9' || s[k] in 'a'..'f' || s[k] in 'A'..'F'
                 else s[k] in '0'..'9')
            ) {
                val d = s[k].digitToInt(if (hex) 16 else 10)
                value = value * (if (hex) 16 else 10) + d
                if (value > 0x10FFFF) overflow = true
                k++
            }
            if (k == digitsStart) return null
            // Consume a trailing ';' when present; semicolon-less numeric
            // refs are still consumed by HTML parsers, so decode either way.
            val end = if (k < s.length && s[k] == ';') k + 1 else k
            return (if (overflow) "\uFFFD" else codePoint(value.toInt())) to end
        }
        // Named: letters/digits, bounded length.
        var k = start
        while (k < s.length && k - start < 12 && s[k].isLetterOrDigit()) k++
        if (k == start) return null
        if (k < s.length && s[k] == ';') {
            val name = s.substring(start, k)
            val decoded = NAMED_ENTITIES[name] ?: return null
            return decoded to (k + 1)
        }
        // Semicolon-less legacy names: longest match that is not followed
        // by alphanumerics/'=' (attribute-value rule; applying it in text
        // too only fails closed because output is re-escaped).
        for (len in minOf(k - start, 6) downTo 2) {
            val name = s.substring(start, start + len)
            if (name in LEGACY_ENTITIES) {
                val next = start + len
                if (next < s.length && (s[next].isLetterOrDigit() || s[next] == '=')) {
                    return null
                }
                return NAMED_ENTITIES.getValue(name) to next
            }
        }
        return null
    }

    private fun codePoint(cp: Int): String =
        if (cp in 1..0x10FFFF && cp !in 0xD800..0xDFFF) {
            String(Character.toChars(cp))
        } else "\uFFFD"

}

/**
 * Allowlist CSS sanitizer. Properties not on the list are dropped; values
 * are rejected if they contain url() to anything but data:image, or any
 * script-capable construct. At-rules: only @media survives (inner rules
 * sanitized recursively); @import / @font-face / @charset / @namespace /
 * @keyframes (animation is fine, but keyframe bodies complicate the
 * allowlist — dropped, documented) are stripped.
 *
 * position:fixed/sticky are rewritten to static and z-index is dropped:
 * a template must not overlay app chrome or fake native UI (UI redress).
 * Templates render inside their own WebView bounds regardless; this keeps
 * them from painting over sibling native views if the host ever composites.
 */
object CssSanitizer {

    private val ALLOWED_PROPS = setOf(
        "color", "background", "background-color", "background-image",
        "background-size", "background-position", "background-repeat",
        "font-family", "font-size", "font-weight", "font-style",
        "line-height", "letter-spacing", "text-align", "text-decoration",
        "text-transform", "white-space", "word-break", "overflow-wrap",
        "margin", "margin-top", "margin-right", "margin-bottom", "margin-left",
        "padding", "padding-top", "padding-right", "padding-bottom", "padding-left",
        "border", "border-width", "border-style", "border-color", "border-radius",
        "border-top", "border-right", "border-bottom", "border-left",
        "width", "height", "min-width", "max-width", "min-height", "max-height",
        "display", "flex", "flex-direction", "flex-wrap", "justify-content",
        "align-items", "align-content", "gap", "grid-template-columns",
        "grid-template-rows", "grid-column", "grid-row",
        "opacity", "visibility", "overflow", "overflow-x", "overflow-y",
        "vertical-align", "list-style", "list-style-type", "box-sizing",
        "box-shadow", "text-shadow", "object-fit", "aspect-ratio",
        "position", "top", "right", "bottom", "left", "float", "clear",
        "transform", "transition", "cursor", "user-select", "pointer-events",
        "accent-color", "caret-color", "outline", "outline-color",
    )

    /** Checked against the CSS-unescaped value, so \75rl(, expr\65ssion(,
     *  javascript\: and comment-merged tokens (expr/**/ession, comments
     *  are stripped first) are all seen in plain form. Legitimate
     *  data:image url(...) spans are scrubbed before this check. */
    private val FORBIDDEN_VALUE = listOf(
        "expression(", "javascript:", "vbscript:", "behavior", "-moz-binding",
        "@import", "url(", "data:", "http:", "https:", "//",
        "image-set(", "cross-fade(", "element(", "paint(", "attr(",
        "var(", "env(", "src(", "<", ">", "{", "}", ";",
    )
    private val DATA_IMAGE_URL = Regex(
        "url\\(\\s*['\"]?data:image/(png|jpeg|gif|webp);base64,[A-Za-z0-9+/]+={0,2}['\"]?\\s*\\)",
        RegexOption.IGNORE_CASE,
    )
    private val SELECTOR_OK = Regex("^[A-Za-z0-9_\\-\\.\\#\\s\\>\\+\\~\\:\\[\\]=\\\"'\\(\\)\\,\\*\\|\\^\\$]+$")
    private val QUERY_OK = Regex("^[A-Za-z0-9_\\-\\s\\:\\(\\)\\,\\.]+$")
    private val PROP_OK = Regex("^[a-z][a-z0-9-]{0,39}$")
    private val IMPORTANT = Regex("!\\s*important\\s*$", RegexOption.IGNORE_CASE)

    /** Shared rule/declaration budget across nested @media blocks. */
    private class Budget {
        var rules = 0
        var declarations = 0
    }

    /** Sanitize a declaration block (style attribute body). */
    fun sanitizeDeclarations(css: String): Pair<String, List<String>> =
        sanitizeDeclarations(css, Budget())

    private fun sanitizeDeclarations(css: String, budget: Budget): Pair<String, List<String>> {
        val dropped = linkedSetOf<String>()
        val kept = mutableListOf<String>()
        for (decl in splitTopLevel(stripComments(TemplateSanitizer.stripControls(css)), ';')) {
            if (decl.isBlank()) continue
            if (++budget.declarations > TemplateLimits.MAX_CSS_DECLARATIONS) {
                dropped += "limit:css-declarations"
                break
            }
            val idx = decl.indexOf(':')
            if (idx < 0) {
                dropped += "css-declaration"
                continue
            }
            // Unescape before the allowlist check: \63olor is color, and
            // the canonical name is what gets emitted.
            val prop = cssUnescape(decl.substring(0, idx).trim()).lowercase()
            if (!PROP_OK.matches(prop)) {
                dropped += "css-property"
                continue
            }
            if (prop !in ALLOWED_PROPS) {
                dropped += prop
                continue
            }
            val rawValue = decl.substring(idx + 1).trim()
            // Validate the unescaped form; emit the authored form. An
            // escape decoding to a structural char (; { } < >) rejects
            // the declaration, so emitted escapes can never re-tokenize
            // into new declarations/rules in the browser.
            val check = cssUnescape(rawValue)
            val important = IMPORTANT.containsMatchIn(check)
            val checkCore = if (important) IMPORTANT.replace(check, "").trim() else check
            if (!valueOk(checkCore)) {
                dropped += "$prop(value)"
                continue
            }
            var emitValue = rawValue
            if (prop == "position") {
                when (val v = checkCore.lowercase()) {
                    "fixed", "sticky" -> {
                        emitValue = "static" + if (important) " !important" else ""
                        dropped += "position:$v->static"
                    }
                    "static", "relative", "absolute" -> Unit
                    else -> {
                        dropped += "position"
                        continue
                    }
                }
            }
            kept += "$prop:$emitValue"
        }
        return kept.joinToString(";") to dropped.toList()
    }

    /** Sanitize a stylesheet (style element body). */
    fun sanitize(css: String): Pair<String, List<String>> =
        sanitize(css, depth = 0, budget = Budget())

    private fun sanitize(css: String, depth: Int, budget: Budget): Pair<String, List<String>> {
        val dropped = linkedSetOf<String>()
        val out = StringBuilder()
        val src = stripComments(TemplateSanitizer.stripControls(css))
        var j = 0
        while (j < src.length) {
            val brace = src.indexOf('{', j)
            if (brace < 0) {
                if (src.substring(j).isNotBlank()) dropped += "css-statement"
                break
            }
            if (++budget.rules > TemplateLimits.MAX_CSS_RULES) {
                dropped += "limit:css-rules"
                break
            }
            var prelude = src.substring(j, brace).trim()
            // Statement at-rules (@import/@charset ...;) end at ';' before
            // the next rule's '{': drop those statements, keep the selector
            // that follows instead of swallowing the whole next rule.
            if (';' in prelude) {
                val parts = prelude.split(';')
                for (stmt in parts.dropLast(1)) {
                    if (stmt.isNotBlank()) dropped += atRuleName(stmt)
                }
                prelude = parts.last().trim()
            }
            val (block, after) = readBlock(src, brace)
            j = after
            when {
                // Escaped at-rules (@\69mport) land here too: the prelude
                // starts with '@' and only plain @media is ever kept.
                prelude.startsWith("@media", ignoreCase = true) &&
                    !prelude.contains('\\') -> {
                    val query = prelude.drop("@media".length).trim()
                    when {
                        depth >= TemplateLimits.MAX_CSS_NESTING ->
                            dropped += "limit:css-nesting"
                        QUERY_OK.matches(query) -> {
                            val (inner, innerDropped) = sanitize(block, depth + 1, budget)
                            dropped += innerDropped
                            if (inner.isNotBlank()) {
                                out.append("@media ").append(query)
                                    .append('{').append(inner).append('}')
                            }
                        }
                        else -> dropped += "@media(query)"
                    }
                }
                prelude.startsWith("@") || prelude.startsWith("\\") ->
                    dropped += atRuleName(prelude)
                prelude.length > TemplateLimits.MAX_SELECTOR_CHARS ->
                    dropped += "limit:selector"
                prelude.isEmpty() || !SELECTOR_OK.matches(prelude) ->
                    dropped += "selector"
                else -> {
                    val (decls, declDropped) = sanitizeDeclarations(block, budget)
                    dropped += declDropped
                    if (decls.isNotBlank()) {
                        out.append(prelude).append('{').append(decls).append('}')
                    }
                }
            }
        }
        return out.toString() to dropped.toList()
    }

    /** Report-safe at-rule name: bounded charset, no free-text echo. */
    private fun atRuleName(stmt: String): String {
        val name = cssUnescape(stmt.trim())
            .substringBefore(' ').substringBefore('(').substringBefore('{')
            .lowercase().take(24)
        return if (name.startsWith("@") &&
            name.all { it == '@' || it in 'a'..'z' || it == '-' }
        ) name else "@rule"
    }

    private fun valueOk(value: String): Boolean {
        if (value.isEmpty()) return false
        val cap = if (value.contains("data:image/", ignoreCase = true)) {
            TemplateLimits.MAX_DATA_IMAGE_CHARS
        } else 8192
        if (value.length > cap) return false
        // Remove legitimate data:image url(...) spans, then any remaining
        // forbidden construct (incl. any other url() ) rejects the value.
        val scrubbed = DATA_IMAGE_URL.replace(value, "none")
        val lower = scrubbed.lowercase()
        return FORBIDDEN_VALUE.none { lower.contains(it) }
    }

    /**
     * Decode CSS escapes for checking: \75rl( -> url(, \69mport -> import,
     * javascript\: -> javascript:. Hex escapes take 1-6 digits plus one
     * optional whitespace terminator; \<newline> is a line continuation;
     * \<char> is that char. Invalid codepoints become U+FFFD.
     */
    fun cssUnescape(s: String): String {
        if (!s.contains('\\')) return s
        val out = StringBuilder(s.length)
        var j = 0
        while (j < s.length) {
            val c = s[j]
            if (c != '\\') {
                out.append(c); j++
                continue
            }
            if (j + 1 >= s.length) {
                out.append('\uFFFD'); j++
                continue
            }
            val next = s[j + 1]
            when {
                next == '\n' || next == '\r' || next == '\u000C' -> {
                    j += 2
                    if (next == '\r' && j < s.length && s[j] == '\n') j++
                }
                next in '0'..'9' || next in 'a'..'f' || next in 'A'..'F' -> {
                    var k = j + 1
                    var value = 0
                    while (k < s.length && k - (j + 1) < 6 &&
                        (s[k] in '0'..'9' || s[k] in 'a'..'f' || s[k] in 'A'..'F')
                    ) {
                        value = value * 16 + s[k].digitToInt(16)
                        k++
                    }
                    // One whitespace terminator is consumed by the escape.
                    if (k < s.length && s[k] in " \t\n\r\u000C") {
                        k++
                        if (s[k - 1] == '\r' && k < s.length && s[k] == '\n') k++
                    }
                    out.append(
                        if (value in 1..0x10FFFF && value !in 0xD800..0xDFFF) {
                            String(Character.toChars(value))
                        } else "\uFFFD",
                    )
                    j = k
                }
                else -> {
                    out.append(next); j += 2
                }
            }
        }
        return out.toString()
    }

    /**
     * Strip CSS comments (merging tokens they split: expr/**/ession is
     * checked as expression), CDATA sections (bogus comments in HTML
     * style elements — contents dropped whole), and CDO/CDC markers
     * (<!-- / -->, which CSS parsers ignore around rules).
     */
    private fun stripComments(css: String): String {
        val out = StringBuilder(css.length)
        var j = 0
        while (j < css.length) {
            when {
                css.startsWith("/*", j) -> {
                    val end = css.indexOf("*/", j + 2)
                    j = if (end < 0) css.length else end + 2
                }
                css.startsWith("<![CDATA[", j) -> {
                    val end = css.indexOf("]]>", j + 9)
                    j = if (end < 0) css.length else end + 3
                }
                css.startsWith("<!--", j) -> j += 4
                css.startsWith("-->", j) -> j += 3
                else -> {
                    out.append(css[j]); j++
                }
            }
        }
        return out.toString()
    }

    /** Split on [sep] outside parentheses/quotes (data: URIs contain ';'). */
    private fun splitTopLevel(s: String, sep: Char): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        var quote: Char? = null
        var start = 0
        for (idx in s.indices) {
            val c = s[idx]
            when {
                quote != null -> if (c == quote) quote = null
                c == '"' || c == '\'' -> quote = c
                c == '(' -> depth++
                c == ')' -> if (depth > 0) depth--
                c == sep && depth == 0 -> {
                    out += s.substring(start, idx); start = idx + 1
                }
            }
        }
        out += s.substring(start)
        return out
    }

    /** Read a balanced {...} block starting at [brace]; returns body + index after. */
    private fun readBlock(s: String, brace: Int): Pair<String, Int> {
        var depth = 0
        var quote: Char? = null
        var j = brace
        while (j < s.length) {
            val c = s[j]
            when {
                quote != null -> if (c == quote) quote = null
                c == '"' || c == '\'' -> quote = c
                c == '{' -> depth++
                c == '}' -> {
                    depth--
                    if (depth == 0) return s.substring(brace + 1, j) to (j + 1)
                }
            }
            j++
        }
        return s.substring(brace + 1) to s.length
    }
}
/** A fetched/pasted template candidate plus its provenance. */
data class TemplateCandidate(
    val id: String,
    val sourceUrl: String?,
    val html: String,
    val sha256: String,
    val pinnedSha256: String? = null,
    val signatureVerified: Boolean = false,
)

sealed interface TemplateFetchResult {
    data class Ok(val candidate: TemplateCandidate) : TemplateFetchResult
    data class Rejected(val reason: String) : TemplateFetchResult
}

/** Raw transport seam so fetch validation is testable without network. */
fun interface TemplateTransport {
    /** Must NOT follow redirects; return them as 3xx + Location. */
    fun get(url: String): RawResponse
}

data class RawResponse(
    val status: Int,
    val contentType: String?,
    val location: String?,
    val body: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is RawResponse && status == other.status &&
            contentType == other.contentType && location == other.location &&
            body.contentEquals(other.body)

    override fun hashCode(): Int =
        31 * (31 * (31 * status + (contentType?.hashCode() ?: 0)) +
            (location?.hashCode() ?: 0)) + body.contentHashCode()
}

/**
 * Fetch policy: https only (initial URL AND every redirect hop), no
 * credentials in URL, size cap, text content-type, optional SHA-256 pin
 * and optional Ed25519 signature (base64 X.509 public key + base64 sig
 * over the raw body bytes). Any violation rejects; nothing is staged.
 */
object TemplateFetcher {

    fun fetch(
        url: String,
        transport: TemplateTransport,
        pinnedSha256: String? = null,
        ed25519PublicKeyBase64: String? = null,
        signatureBase64: String? = null,
    ): TemplateFetchResult {
        var current = url.trim()
        var hops = 0
        while (true) {
            validateHttpsUrl(current)?.let { return TemplateFetchResult.Rejected(it) }
            val resp = try {
                transport.get(current)
            } catch (e: Exception) {
                return TemplateFetchResult.Rejected("fetch failed: ${e.javaClass.simpleName}")
            }
            if (resp.status in 300..399) {
                val loc = resp.location
                    ?: return TemplateFetchResult.Rejected("redirect without Location")
                if (++hops > TemplateLimits.MAX_REDIRECTS) {
                    return TemplateFetchResult.Rejected("too many redirects")
                }
                // Reject whitespace/control/backslash Locations outright
                // (parser-differential smuggling), then resolve relative
                // redirects and re-validate next loop: http:// downgrade,
                // embedded credentials, fragments and private-IP hosts in
                // a redirect are all rejected by validateHttpsUrl.
                if (loc.length > 4096 || loc.any { it.code <= 0x20 || it.code == 0x7f || it == '\\' }) {
                    return TemplateFetchResult.Rejected("bad redirect Location")
                }
                current = try {
                    URI(current).resolve(loc).toString()
                } catch (e: Exception) {
                    return TemplateFetchResult.Rejected("bad redirect Location")
                }
                continue
            }
            if (resp.status != 200) {
                return TemplateFetchResult.Rejected("HTTP ${resp.status}")
            }
            val ct = resp.contentType?.substringBefore(';')?.trim()?.lowercase()
            if (ct != null && ct !in setOf("text/html", "text/plain", "application/xhtml+xml")) {
                // Reason is static: server-supplied values are never
                // echoed into errors/logs (redaction).
                return TemplateFetchResult.Rejected("content-type not allowed")
            }
            return validateBody(
                resp.body, sourceUrl = current, pinnedSha256,
                ed25519PublicKeyBase64, signatureBase64,
            )
        }
    }

    /** Validate raw bytes (also used for pasted/imported templates). */
    fun validateBody(
        body: ByteArray,
        sourceUrl: String?,
        pinnedSha256: String? = null,
        ed25519PublicKeyBase64: String? = null,
        signatureBase64: String? = null,
    ): TemplateFetchResult {
        if (body.isEmpty()) return TemplateFetchResult.Rejected("empty template")
        if (body.size > TemplateLimits.MAX_SOURCE_BYTES) {
            return TemplateFetchResult.Rejected(
                "template ${body.size} bytes exceeds ${TemplateLimits.MAX_SOURCE_BYTES}",
            )
        }
        encodingRejection(body)?.let { return TemplateFetchResult.Rejected(it) }
        val sha = sha256Hex(body)
        if (pinnedSha256 != null &&
            !MessageDigest.isEqual(
                sha.toByteArray(Charsets.US_ASCII),
                pinnedSha256.trim().lowercase().toByteArray(Charsets.US_ASCII),
            )
        ) {
            return TemplateFetchResult.Rejected("SHA-256 pin mismatch")
        }
        var sigVerified = false
        if (ed25519PublicKeyBase64 != null || signatureBase64 != null) {
            if (ed25519PublicKeyBase64 == null || signatureBase64 == null) {
                return TemplateFetchResult.Rejected("signature requires both key and signature")
            }
            sigVerified = verifyEd25519(body, ed25519PublicKeyBase64, signatureBase64)
            if (!sigVerified) return TemplateFetchResult.Rejected("signature verification failed")
        }
        val html = try {
            // Strict UTF-8: malformed bytes reject rather than mojibake-parse.
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(body)).toString()
        } catch (e: Exception) {
            // Strict decoder also rejects overlong forms (C0 AF, E0 80 AF),
            // UTF-8-encoded surrogates (ED A0 80) and >U+10FFFF sequences.
            return TemplateFetchResult.Rejected("template is not valid UTF-8")
        }
        if (html.any { it.code in 0x80..0x9f || it.code == 0xfeff }) {
            return TemplateFetchResult.Rejected("template contains control characters")
        }
        if (UTF7_SEQUENCE.containsMatchIn(html)) {
            return TemplateFetchResult.Rejected("template contains UTF-7 sequences")
        }
        return TemplateFetchResult.Ok(
            TemplateCandidate(
                id = "custom-" + sha.take(12),
                sourceUrl = sourceUrl,
                html = html,
                sha256 = sha,
                pinnedSha256 = pinnedSha256?.trim()?.lowercase(),
                signatureVerified = sigVerified,
            ),
        )
    }

    /**
     * BOM / control-byte gate, run before decoding. UTF-8, UTF-16 and
     * UTF-32 BOMs all reject (a BOM invites charset sniffing downstream;
     * templates are plain UTF-8 with no BOM). NUL and other C0 controls
     * except tab/LF/CR, plus DEL, reject — they have no place in HTML
     * source and are a classic parser-differential vector. Charset
     * <meta> declarations are irrelevant: the sanitizer drops <meta>
     * and the emitted document pins charset=utf-8.
     */
    private fun encodingRejection(body: ByteArray): String? {
        fun startsWith(vararg bytes: Int): Boolean =
            body.size >= bytes.size && bytes.indices.all { body[it] == bytes[it].toByte() }
        if (startsWith(0xEF, 0xBB, 0xBF) || // UTF-8 BOM
            startsWith(0xFF, 0xFE) || // UTF-16LE / UTF-32LE BOM
            startsWith(0xFE, 0xFF) || // UTF-16BE BOM
            startsWith(0x00, 0x00, 0xFE, 0xFF) // UTF-32BE BOM
        ) {
            return "template must be UTF-8 without BOM"
        }
        for (b in body) {
            val v = b.toInt() and 0xFF
            if ((v < 0x20 && v != 0x09 && v != 0x0A && v != 0x0D) || v == 0x7F) {
                return "template contains control characters"
            }
        }
        return null
    }

    /** UTF-7 shift sequences for markup-significant chars (+ADw- is '<',
     *  +AD4- '>', +ACY- '&', +ACI- '"', +ACc- '\'', +/v.. is the UTF-7
     *  BOM). Rejected even though output pins UTF-8: no layer downstream
     *  should ever get a chance to reinterpret the bytes. */
    private val UTF7_SEQUENCE = Regex(
        "\\+(ADw|AD4|ACY|ACI|ACc|AC8|AD0|ADs|ADq|/v)",
        RegexOption.IGNORE_CASE,
    )

    /**
     * https-only URL gate for the initial URL and every redirect hop.
     * Rejects embedded credentials, fragments, whitespace/control/
     * backslash smuggling, localhost/.local names, and private /
     * loopback / link-local / reserved IP literals in every form
     * inet_aton-style parsers accept (dotted quad, short forms like
     * 127.1, single decimal 2130706433, hex 0x7f000001, octal
     * 0177.0.0.1, IPv6 incl. v4-mapped/NAT64/6to4 embeddings).
     * Returns a static, redacted reason or null when acceptable.
     * Hostnames are NOT resolved here (no DNS in validation); the real
     * transport resolves and re-checks before connecting.
     */
    fun validateHttpsUrl(url: String): String? {
        if (url.isEmpty() || url.length > 4096 ||
            url.any { it.code <= 0x20 || it.code == 0x7f || it == '\\' }
        ) {
            return "unparseable URL"
        }
        val uri = try { URI(url) } catch (e: Exception) { return "unparseable URL" }
        if (uri.scheme?.lowercase() != "https") return "only https:// template URLs allowed"
        if (uri.userInfo != null) return "URLs with embedded credentials not allowed"
        if (uri.fragment != null) return "URL fragments not allowed"
        if (uri.port != -1 && uri.port !in 1..65535) return "URL port out of range"
        // java.net.URI keeps the brackets on IPv6 literal hosts.
        val host = uri.host?.lowercase()?.removeSuffix(".")
            ?.removeSurrounding("[", "]")
        if (host.isNullOrBlank()) return "URL has no host"
        if ('%' in host) return "URL host not allowed" // zone ids / encoded hosts
        if (host == "localhost" || host.endsWith(".localhost") ||
            host.endsWith(".local")
        ) {
            return "local template hosts not allowed"
        }
        if (':' in host) {
            val bytes = parseIpv6(host) ?: return "URL host not allowed"
            if (!isPublicIpv6(bytes)) return "non-public template host not allowed"
            return null
        }
        when (val numeric = parseNumericIpv4(host)) {
            is NumericHost.Address ->
                if (!isPublicIpv4(numeric.value)) {
                    return "non-public template host not allowed"
                }
            NumericHost.Invalid -> return "URL host not allowed"
            NumericHost.NotNumeric -> Unit // ordinary DNS name
        }
        return null
    }

    private sealed interface NumericHost {
        data class Address(val value: Long) : NumericHost
        data object Invalid : NumericHost
        data object NotNumeric : NumericHost
    }

    /**
     * inet_aton grammar: 1-4 dot-separated parts, each decimal, octal
     * (leading 0) or hex (0x). All parts but the last are single bytes;
     * the last fills the remaining bytes (127.1 == 127.0.0.1). A host
     * whose parts are all numeric but out of range is Invalid (reject),
     * never handed to DNS where another parser might read it as an IP.
     */
    private fun parseNumericIpv4(host: String): NumericHost {
        val parts = host.split('.')
        if (parts.any { it.isEmpty() }) return NumericHost.NotNumeric
        val values = mutableListOf<Long>()
        for (part in parts) {
            val value = parseNumericPart(part) ?: return NumericHost.NotNumeric
            values += value
        }
        if (parts.size > 4) return NumericHost.Invalid
        for (v in values.dropLast(1)) {
            if (v > 0xFF) return NumericHost.Invalid
        }
        val lastBits = 8 * (5 - parts.size)
        if (values.last() >= (1L shl lastBits)) return NumericHost.Invalid
        var addr = values.last()
        for ((index, v) in values.dropLast(1).withIndex()) {
            addr = addr or (v shl (24 - 8 * index))
        }
        return NumericHost.Address(addr)
    }

    private fun parseNumericPart(part: String): Long? {
        val (digits, radix) = when {
            part.startsWith("0x", ignoreCase = true) -> part.drop(2) to 16
            part.length > 1 && part[0] == '0' -> part.drop(1) to 8
            else -> part to 10
        }
        if (digits.isEmpty() || digits.length > 10) return null
        var value = 0L
        for (c in digits) {
            val d = c.digitToIntOrNull(radix) ?: return null
            value = value * radix + d
            if (value > 0xFFFF_FFFFL) return Long.MAX_VALUE // out of range marker
        }
        return value
    }

    /** Strict IPv6 literal parse (no DNS): 8 groups, one "::", optional
     *  dotted-quad tail. Returns 16 bytes or null. */
    private fun parseIpv6(host: String): ByteArray? {
        val halves = host.split("::")
        if (halves.size > 2) return null
        fun groups(text: String): List<Int>? {
            if (text.isEmpty()) return emptyList()
            val out = mutableListOf<Int>()
            val parts = text.split(':')
            for ((index, part) in parts.withIndex()) {
                if (part.contains('.')) {
                    if (index != parts.lastIndex) return null
                    val quad = part.split('.')
                    if (quad.size != 4) return null
                    var hi = 0
                    var lo = 0
                    for ((qi, q) in quad.withIndex()) {
                        if (q.isEmpty() || q.length > 3 ||
                            (q.length > 1 && q[0] == '0') ||
                            q.any { it !in '0'..'9' }
                        ) return null
                        val v = q.toInt()
                        if (v > 255) return null
                        if (qi < 2) hi = (hi shl 8) or v else lo = (lo shl 8) or v
                    }
                    out += hi; out += lo
                } else {
                    if (part.isEmpty() || part.length > 4 ||
                        part.any { it.digitToIntOrNull(16) == null }
                    ) return null
                    out += part.toInt(16)
                }
            }
            return out
        }
        val head = groups(halves[0]) ?: return null
        val tail = if (halves.size == 2) groups(halves[1]) ?: return null else emptyList()
        val all = when {
            halves.size == 1 -> if (head.size == 8) head else return null
            head.size + tail.size > 7 -> return null
            else -> head + List(8 - head.size - tail.size) { 0 } + tail
        }
        val bytes = ByteArray(16)
        for ((index, group) in all.withIndex()) {
            bytes[index * 2] = (group shr 8).toByte()
            bytes[index * 2 + 1] = group.toByte()
        }
        return bytes
    }

    /** Public = globally routable unicast. Everything else rejects. */
    fun isPublicIpv4(addr: Long): Boolean {
        val a = (addr shr 24) and 0xFF
        val b = (addr shr 16) and 0xFF
        val c = (addr shr 8) and 0xFF
        return when {
            a == 0L -> false // 0.0.0.0/8 "this host"
            a == 10L -> false // private
            a == 100L && b in 64..127 -> false // CGNAT 100.64/10
            a == 127L -> false // loopback
            a == 169L && b == 254L -> false // link-local
            a == 172L && b in 16..31 -> false // private
            a == 192L && b == 0L && c == 0L -> false // 192.0.0.0/24 special
            a == 192L && b == 0L && c == 2L -> false // TEST-NET-1
            a == 192L && b == 168L -> false // private
            a == 198L && b in 18..19 -> false // benchmarking 198.18/15
            a == 198L && b == 51L && c == 100L -> false // TEST-NET-2
            a == 203L && b == 0L && c == 113L -> false // TEST-NET-3
            a >= 224L -> false // multicast + reserved + broadcast
            else -> true
        }
    }

    fun isPublicIpv6(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false
        fun u(i: Int) = bytes[i].toInt() and 0xFF
        fun embeddedV4(offset: Int): Long =
            (u(offset).toLong() shl 24) or (u(offset + 1).toLong() shl 16) or
                (u(offset + 2).toLong() shl 8) or u(offset + 3).toLong()
        val first12Zero = (0 until 12).all { bytes[it] == 0.toByte() }
        return when {
            // ::, ::1 and v4-compatible ::a.b.c.d
            first12Zero -> isPublicIpv4(embeddedV4(12)) &&
                embeddedV4(12) > 1
            // ::ffff:a.b.c.d v4-mapped
            (0 until 10).all { bytes[it] == 0.toByte() } &&
                u(10) == 0xFF && u(11) == 0xFF -> isPublicIpv4(embeddedV4(12))
            // 64:ff9b::/96 NAT64 embeds the v4 target
            u(0) == 0x00 && u(1) == 0x64 && u(2) == 0xFF && u(3) == 0x9B &&
                (4 until 12).all { bytes[it] == 0.toByte() } ->
                isPublicIpv4(embeddedV4(12))
            u(0) == 0x00 && u(1) == 0x64 && u(2) == 0xFF && u(3) == 0x9B &&
                u(4) == 0x00 && u(5) == 0x01 -> false // 64:ff9b:1::/48 local NAT64
            u(0) == 0x01 && (1 until 8).all { bytes[it] == 0.toByte() } ->
                false // 100::/64 discard-only
            u(0) == 0x20 && u(1) == 0x01 && u(2) == 0x0D && u(3) == 0xB8 ->
                false // documentation
            u(0) == 0x20 && u(1) == 0x01 && u(2) == 0x00 && u(3) == 0x02 ->
                false // benchmarking 2001:2::/48
            u(0) == 0x20 && u(1) == 0x01 && (u(2) and 0xFE) == 0x20 ->
                false // ORCHIDv2 2001:20::/28 (incl. deprecated 2001:10::/28-ish)
            u(0) == 0x20 && u(1) == 0x02 -> isPublicIpv4(embeddedV4(2)) // 6to4
            (u(0) and 0xFE) == 0xFC -> false // fc00::/7 unique-local
            u(0) == 0xFE && (u(1) and 0xC0) == 0x80 -> false // fe80::/10 link-local
            u(0) == 0xFF -> false // multicast
            else -> true
        }
    }

    /** Resolved-address check for the transport (DNS-rebinding guard). */
    fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress ||
            address.isAnyLocalAddress
        ) return false
        val bytes = address.address
        return when (bytes.size) {
            4 -> isPublicIpv4(
                bytes.fold(0L) { acc, byte -> (acc shl 8) or (byte.toInt() and 0xFF).toLong() },
            )
            16 -> isPublicIpv6(bytes)
            else -> false
        }
    }

    fun sha256Hex(body: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(body)
            .joinToString("") { "%02x".format(it) }

    private fun verifyEd25519(body: ByteArray, pubB64: String, sigB64: String): Boolean =
        try {
            val key = KeyFactory.getInstance("Ed25519").generatePublic(
                X509EncodedKeySpec(Base64.getDecoder().decode(pubB64)),
            )
            val sig = Signature.getInstance("Ed25519")
            sig.initVerify(key)
            sig.update(body)
            sig.verify(Base64.getDecoder().decode(sigB64))
        } catch (e: Exception) {
            false
        }
}

/**
 * Real transport: HttpsURLConnection, manual redirects, streaming cap.
 *
 * DNS-rebinding guard: the host is resolved through [resolver] before
 * connecting and EVERY returned address must be public — a name that
 * resolves to a private/loopback/link-local/reserved address (or mixes
 * one in) is refused, so a template URL cannot reach LAN services.
 * Residual (TOCTOU): HttpsURLConnection re-resolves the name itself;
 * pinning the checked address would break TLS SNI/certificate hostname
 * verification, so a resolver that changes its answer between the check
 * and the connect (TTL-0 rebinding) is not fully excluded. The check
 * still stops the static and first-answer rebinding cases, and the
 * response is only ever parsed as an untrusted template.
 * [resolver] is injectable so the guard is testable without network.
 */
class HttpsTemplateTransport(
    private val resolver: (String) -> List<InetAddress> =
        { host -> InetAddress.getAllByName(host).toList() },
) : TemplateTransport {
    override fun get(url: String): RawResponse {
        // Defense in depth: never trust that the caller validated.
        TemplateFetcher.validateHttpsUrl(url)?.let {
            throw IOException("template URL rejected")
        }
        val host = URI(url).host?.removeSurrounding("[", "]")
            ?: throw IOException("template URL rejected")
        val addresses = try {
            resolver(host)
        } catch (e: Exception) {
            throw IOException("template host resolution failed")
        }
        if (addresses.isEmpty() ||
            addresses.any { !TemplateFetcher.isPublicAddress(it) }
        ) {
            throw IOException("template host resolves to a non-public address")
        }
        val conn = URL(url).openConnection() as HttpsURLConnection
        conn.instanceFollowRedirects = false
        conn.connectTimeout = TemplateLimits.FETCH_CONNECT_TIMEOUT_MS
        conn.readTimeout = TemplateLimits.FETCH_READ_TIMEOUT_MS
        conn.setRequestProperty("Accept", "text/html, text/plain")
        // No cookies, no Authorization, no account headers: a template
        // fetch must never carry app credentials to a third-party host.
        try {
            val status = conn.responseCode
            val body = if (status == 200) {
                conn.inputStream.use { input ->
                    val buf = ByteArray(TemplateLimits.MAX_SOURCE_BYTES + 1)
                    var read = 0
                    while (read < buf.size) {
                        val r = input.read(buf, read, buf.size - read)
                        if (r < 0) break
                        read += r
                    }
                    buf.copyOf(read) // >cap sentinel preserved for rejection
                }
            } else ByteArray(0)
            return RawResponse(
                status = status,
                contentType = conn.contentType,
                location = conn.getHeaderField("Location"),
                body = body,
            )
        } finally {
            conn.disconnect()
        }
    }
}

/** Persisted state. Stored in the encrypted KV under [KEY]; fail-closed. */
data class TemplateState(
    val enabledId: String = BUILTIN_TEMPLATE_ID,
    val custom: TemplateCandidate? = null,
)

class TemplateStore(private val kv: KvStore) {
    /**
     * Fail-closed load. Unknown fields are tolerated (ignored) for
     * forward compatibility, but anything load-bearing that is missing,
     * mistyped, oversize, hash/pin-mismatched, encoding-invalid or
     * pointing at a non-https source drops the custom template; a
     * tampered enabledId that does not name the surviving custom
     * template falls back to builtin. Duplicate JSON keys are rejected
     * by MiniJson itself. Nothing here echoes stored content.
     */
    fun load(): TemplateState {
        val raw = try { kv.read(KEY) } catch (e: Exception) { return TemplateState() }
            ?: return TemplateState()
        // Stored JSON for a max-size template, worst-case \uXXXX escaping,
        // is ~1.6MB; anything beyond is not ours — do not even parse it.
        if (raw.length > MAX_STORED_CHARS) return TemplateState()
        return try {
            val obj = MiniJson.parseObject(raw)
            val enabled = obj["enabledId"] as? String
            val custom = when (val customRaw = obj["custom"]) {
                null -> null
                is Map<*, *> -> parseCustom(customRaw)
                else -> null // mistyped custom: drop, fail closed
            }
            TemplateState(
                enabledId = if (custom != null && enabled == custom.id) enabled
                else BUILTIN_TEMPLATE_ID,
                custom = custom,
            )
        } catch (e: Exception) {
            TemplateState() // fail closed to builtin
        }
    }

    private fun parseCustom(obj: Map<*, *>): TemplateCandidate? {
        val html = obj["html"] as? String ?: return null
        val sha = obj["sha256"] as? String ?: return null
        val id = obj["id"] as? String ?: return null
        // Optional fields: absent/null is fine, present-but-mistyped drops.
        val sourceUrl = when (val v = obj["sourceUrl"]) {
            null -> null
            is String -> v
            else -> return null
        }
        val pinned = when (val v = obj["pinnedSha256"]) {
            null -> null
            is String -> v
            else -> return null
        }
        val sigVerified = when (val v = obj["signatureVerified"]) {
            null -> false
            is Boolean -> v
            else -> return null
        }
        if (sourceUrl != null && TemplateFetcher.validateHttpsUrl(sourceUrl) != null) {
            return null
        }
        // Full re-validation of the stored body: size cap, BOM/control/
        // UTF-7 encoding gates, strict UTF-8 and the SHA-256 pin. The
        // stored sha must equal the recomputed one and the id must be
        // the derived id — any tampering drops the custom template.
        val check = TemplateFetcher.validateBody(
            html.toByteArray(Charsets.UTF_8), sourceUrl, pinned,
        ) as? TemplateFetchResult.Ok ?: return null
        if (check.candidate.sha256 != sha || check.candidate.id != id) return null
        return check.candidate.copy(signatureVerified = sigVerified)
    }

    fun save(state: TemplateState) {
        // Never persist a state load() would reject: re-validate the
        // candidate and the enabled pointer before writing.
        val custom = state.custom?.takeIf { candidate ->
            val check = TemplateFetcher.validateBody(
                candidate.html.toByteArray(Charsets.UTF_8),
                candidate.sourceUrl, candidate.pinnedSha256,
            ) as? TemplateFetchResult.Ok
            check != null && check.candidate.sha256 == candidate.sha256 &&
                check.candidate.id == candidate.id &&
                (candidate.sourceUrl == null ||
                    TemplateFetcher.validateHttpsUrl(candidate.sourceUrl) == null)
        }
        val obj = linkedMapOf<String, Any?>(
            "enabledId" to if (custom != null && state.enabledId == custom.id) {
                state.enabledId
            } else BUILTIN_TEMPLATE_ID,
            "custom" to custom?.let {
                linkedMapOf<String, Any?>(
                    "id" to it.id,
                    "sourceUrl" to it.sourceUrl,
                    "html" to it.html,
                    "sha256" to it.sha256,
                    "pinnedSha256" to it.pinnedSha256,
                    "signatureVerified" to it.signatureVerified,
                )
            },
        )
        kv.write(KEY, MiniJson.stringify(obj))
    }

    companion object {
        const val KEY = "templates.v1"
        private const val MAX_STORED_CHARS = 2_000_000
    }
}

/**
 * Candidate lifecycle: stage -> preview -> explicit enable. Staging or
 * previewing NEVER changes what is enabled. Any render failure of the
 * enabled custom template falls back to builtin for that render and the
 * caller is told via [RenderOutcome.usedFallback].
 */
class TemplateManager(private val store: TemplateStore) {

    private var staged: TemplateCandidate? = null

    /**
     * SHA-256 of the exact bytes most recently previewed, or null when
     * nothing has been previewed since staging. Enabling with
     * [enableStaged] (expectedSha256 overload) binds enable to preview:
     * if the staged candidate changed after preview, enable refuses.
     */
    var previewedSha256: String? = null
        private set

    fun state(): TemplateState = store.load()

    /**
     * Stage a candidate after re-validating it (size/encoding/pin and
     * derived id/sha must all check out — a hand-constructed candidate
     * object is not trusted). Returns false and stages nothing when
     * invalid. Staging clears any previous preview binding.
     */
    fun stage(candidate: TemplateCandidate): Boolean {
        val check = TemplateFetcher.validateBody(
            candidate.html.toByteArray(Charsets.UTF_8),
            candidate.sourceUrl, candidate.pinnedSha256,
        ) as? TemplateFetchResult.Ok
        if (check == null || check.candidate.sha256 != candidate.sha256 ||
            check.candidate.id != candidate.id ||
            (candidate.sourceUrl != null &&
                TemplateFetcher.validateHttpsUrl(candidate.sourceUrl) != null)
        ) {
            staged = null
            previewedSha256 = null
            return false
        }
        staged = candidate
        previewedSha256 = null
        return true
    }

    fun stagedCandidate(): TemplateCandidate? = staged

    /** Preview result bound to the exact candidate bytes rendered. */
    data class BoundPreview(
        val rendered: RenderedTemplate,
        val candidateId: String,
        val sha256: String,
    )

    /** Render the staged candidate with sample/real data. No state change
     *  to what is enabled; records [previewedSha256]. */
    fun preview(data: TemplateData): RenderedTemplate? =
        previewBound(data)?.rendered

    fun previewBound(data: TemplateData): BoundPreview? {
        val c = staged ?: return null
        val rendered = TemplateSanitizer.render(c.html, data)
        previewedSha256 = c.sha256
        return BoundPreview(rendered, c.id, c.sha256)
    }

    /**
     * Enable only if the staged bytes are exactly the previewed bytes
     * ([expectedSha256] from [BoundPreview.sha256] / [previewedSha256]).
     * A mismatch refuses and keeps the candidate staged for re-preview.
     */
    fun enableStaged(expectedSha256: String): Boolean {
        val c = staged ?: return false
        val expected = expectedSha256.trim().lowercase()
        if (!MessageDigest.isEqual(
                c.sha256.toByteArray(Charsets.US_ASCII),
                expected.toByteArray(Charsets.US_ASCII),
            )
        ) {
            return false
        }
        return enableStaged()
    }

    /** Explicit user action only. Persists candidate + enabled id. */
    fun enableStaged(): Boolean {
        val c = staged ?: return false
        // Re-validate at enable time: staged bytes must still match pin.
        val check = TemplateFetcher.validateBody(
            c.html.toByteArray(Charsets.UTF_8), c.sourceUrl, c.pinnedSha256,
        )
        if (check !is TemplateFetchResult.Ok ||
            check.candidate.sha256 != c.sha256
        ) {
            staged = null
            previewedSha256 = null
            return false
        }
        store.save(TemplateState(enabledId = c.id, custom = c))
        staged = null
        previewedSha256 = null
        return true
    }

    fun discardStaged() {
        staged = null
        previewedSha256 = null
    }

    /**
     * Stage the stored (saved but disabled) custom template so it can
     * be previewed and re-enabled through the same hash-bound path —
     * re-enabling never bypasses preview. False when none is stored.
     */
    fun stageStoredCustom(): Boolean {
        val custom = store.load().custom ?: return false
        return stage(custom)
    }

    /**
     * Check the stored custom template's source for new bytes.
     * An available update is STAGED for preview only — the enabled
     * template (custom or builtin) is never changed here, and
     * enabling still requires preview + explicit tap. Up-to-date /
     * no-source / rejected leave staging and enabled state untouched.
     */
    fun checkForUpdate(transport: TemplateTransport): TemplateUpdateCheck {
        val result = TemplateUpdateChecker.check(store.load().custom, transport)
        if (result is TemplateUpdateCheck.UpdateAvailable) {
            if (!stage(result.candidate)) {
                return TemplateUpdateCheck.Rejected("update failed validation")
            }
        }
        return result
    }

    /** Roll back to builtin (keeps the custom template stored, disabled). */
    fun rollbackToBuiltin() {
        val s = store.load()
        store.save(s.copy(enabledId = BUILTIN_TEMPLATE_ID))
    }

    data class RenderOutcome(
        val rendered: RenderedTemplate,
        val templateId: String,
        val usedFallback: Boolean,
    )

    fun renderEnabled(data: TemplateData): RenderOutcome {
        val s = store.load()
        val custom = s.custom
        if (s.enabledId != BUILTIN_TEMPLATE_ID && custom != null) {
            try {
                return RenderOutcome(
                    TemplateSanitizer.render(custom.html, data),
                    custom.id, usedFallback = false,
                )
            } catch (e: Exception) {
                // fall through to builtin
            }
        }
        return RenderOutcome(
            TemplateSanitizer.render(BUILTIN_TEMPLATE, data),
            BUILTIN_TEMPLATE_ID,
            usedFallback = s.enabledId != BUILTIN_TEMPLATE_ID,
        )
    }
}

// ---- completion slice: samples, placeholder catalog, update check,
// ---- file import/export guards (all pure JVM, same hard lines) ----

/**
 * One allowlisted placeholder, documented for the settings UI.
 * [TemplatePlaceholderCatalog.entries] must cover
 * [TemplateData.ALLOWED_KEYS] exactly — a test pins the two sets
 * together so the reference list can never drift from the allowlist
 * (and can never advertise a secret key that does not exist).
 */
data class TemplatePlaceholderDoc(
    val key: String,
    /** Human meaning shown in the reference list. */
    val meaning: String,
    /** True for quota numbers, false for account text. */
    val isNumber: Boolean,
    /** Example rendered value (illustrative only). */
    val example: String,
) {
    /** Copy-paste form, e.g. `{{note}}`. */
    val token: String get() = "{{$key}}"
}

object TemplatePlaceholderCatalog {
    val entries: List<TemplatePlaceholderDoc> = listOf(
        TemplatePlaceholderDoc("note", "账号备注 / 显示名", false, "示例账号"),
        TemplatePlaceholderDoc("email", "账号邮箱", false, "name@example.com"),
        TemplatePlaceholderDoc(
            "cfId", "Cloudflare Account ID", false,
            "0123456789abcdef0123456789abcdef",
        ),
        TemplatePlaceholderDoc(
            "workersUsed", "Workers 今日请求数（已用）", true, "37214",
        ),
        TemplatePlaceholderDoc(
            "workersLimit", "Workers 每日请求上限（仅今日窗口）", true, "100000",
        ),
        TemplatePlaceholderDoc(
            "quotaPercent", "Workers 用量百分比（仅今日窗口，如 37.2）",
            true, "37.2",
        ),
        TemplatePlaceholderDoc("kvReadsUsed", "KV 读取次数（已用）", true, "1204"),
        TemplatePlaceholderDoc(
            "kvReadsLimit", "KV 每日读取上限（仅今日窗口）", true, "100000",
        ),
        TemplatePlaceholderDoc("kvWritesUsed", "KV 写入次数（已用）", true, "86"),
        TemplatePlaceholderDoc(
            "kvWritesLimit", "KV 每日写入上限（仅今日窗口）", true, "1000",
        ),
        TemplatePlaceholderDoc("d1RowsRead", "D1 行读数", true, "50210"),
        TemplatePlaceholderDoc("d1RowsWritten", "D1 行写数", true, "1930"),
        TemplatePlaceholderDoc("r2BytesUsed", "R2 存储字节数", true, "734003200"),
        TemplatePlaceholderDoc(
            "storageBytesUsed", "KV 存储字节数", true, "1048576",
        ),
    )

    fun docFor(key: String): TemplatePlaceholderDoc? =
        entries.firstOrNull { it.key == key }
}

/**
 * Built-in sample templates: real, usable starting points shipped in
 * the app so a user can preview + enable a theme in two taps without
 * hosting anything, and copy the source (export) as a base for their
 * own. Samples go through the EXACT same path as fetched/pasted
 * templates — [candidate] runs [TemplateFetcher.validateBody], the
 * settings page stages + previews + hash-bound enables — and each
 * sample must sanitize clean (pinned by test). No sample contains
 * script, remote resources or non-allowlisted placeholders.
 */
data class SampleTemplate(
    val id: String,
    val label: String,
    val description: String,
    val html: String,
) {
    /** Validated candidate (sourceUrl null = local), or Rejected. */
    fun candidate(): TemplateFetchResult =
        TemplateFetcher.validateBody(html.toByteArray(Charsets.UTF_8), null)

    val sha256: String
        get() = TemplateFetcher.sha256Hex(html.toByteArray(Charsets.UTF_8))
}

val SAMPLE_TEMPLATES: List<SampleTemplate> = listOf(
    SampleTemplate(
        id = "sample-clean",
        label = "简洁用量卡",
        description = "浅色卡片：账号、Workers 用量与百分比、KV / D1 / 存储概览",
        html = """
            <style>
            body{font-family:sans-serif;margin:0;color:#1e232e;background:#f4f6fb}
            .card{margin:12px;padding:18px;background:#ffffff;border:1px solid #d8deea;border-radius:16px}
            .note{font-size:20px;font-weight:700}
            .sub{color:#5a6478;font-size:13px;margin-top:4px;word-break:break-all}
            .big{font-size:34px;font-weight:700;margin-top:16px;color:#f6821f}
            .cap{color:#5a6478;font-size:13px}
            .grid{display:grid;grid-template-columns:1fr 1fr;gap:10px;margin-top:16px}
            .cell{background:#f4f6fb;border-radius:12px;padding:10px 12px}
            .k{color:#5a6478;font-size:12px}
            .v{font-size:16px;font-weight:600;margin-top:2px}
            </style>
            <div class="card">
            <div class="note">{{note}}</div>
            <div class="sub">{{email}}</div>
            <div class="sub">{{cfId}}</div>
            <div class="big">{{quotaPercent}}%</div>
            <div class="cap">Workers 今日用量 {{workersUsed}} / {{workersLimit}}</div>
            <div class="grid">
            <div class="cell"><div class="k">KV 读取</div><div class="v">{{kvReadsUsed}} / {{kvReadsLimit}}</div></div>
            <div class="cell"><div class="k">KV 写入</div><div class="v">{{kvWritesUsed}} / {{kvWritesLimit}}</div></div>
            <div class="cell"><div class="k">D1 行读 / 行写</div><div class="v">{{d1RowsRead}} / {{d1RowsWritten}}</div></div>
            <div class="cell"><div class="k">存储字节 R2 / KV</div><div class="v">{{r2BytesUsed}} / {{storageBytesUsed}}</div></div>
            </div>
            </div>
        """.trimIndent(),
    ),
    SampleTemplate(
        id = "sample-dark",
        label = "深色仪表盘",
        description = "深色渐变：大号百分比 + 用量明细表，适合夜间查看",
        html = """
            <style>
            body{font-family:sans-serif;margin:0;color:#e8ecf4;background:#10141d}
            .card{margin:12px;padding:20px;border-radius:18px;background:linear-gradient(135deg,#1b2334,#121826);border:1px solid #2b3550}
            .note{font-size:18px;font-weight:700;letter-spacing:1px}
            .sub{color:#93a0b8;font-size:12px;margin-top:4px;word-break:break-all}
            .big{font-size:48px;font-weight:700;margin-top:18px;color:#ffb86b;text-align:center}
            .cap{color:#93a0b8;font-size:13px;text-align:center}
            table{width:100%;margin-top:18px}
            td{padding:8px 4px;font-size:14px;border-top:1px solid #2b3550}
            .k{color:#93a0b8}
            .v{text-align:right;font-weight:600}
            </style>
            <div class="card">
            <div class="note">{{note}}</div>
            <div class="sub">{{email}} · {{cfId}}</div>
            <div class="big">{{quotaPercent}}%</div>
            <div class="cap">Workers {{workersUsed}} / {{workersLimit}}</div>
            <table>
            <tr><td class="k">KV 读取</td><td class="v">{{kvReadsUsed}} / {{kvReadsLimit}}</td></tr>
            <tr><td class="k">KV 写入</td><td class="v">{{kvWritesUsed}} / {{kvWritesLimit}}</td></tr>
            <tr><td class="k">D1 行读</td><td class="v">{{d1RowsRead}}</td></tr>
            <tr><td class="k">D1 行写</td><td class="v">{{d1RowsWritten}}</td></tr>
            <tr><td class="k">R2 存储（字节）</td><td class="v">{{r2BytesUsed}}</td></tr>
            <tr><td class="k">KV 存储（字节）</td><td class="v">{{storageBytesUsed}}</td></tr>
            </table>
            </div>
        """.trimIndent(),
    ),
)

/** Sample whose exact bytes hash to [sha256], or null. */
fun sampleTemplateForSha(sha256: String): SampleTemplate? =
    SAMPLE_TEMPLATES.firstOrNull { it.sha256 == sha256 }

/**
 * Display label for a candidate's origin: built-in sample name,
 * source host only (never path/query/userinfo), or local import.
 * Pure so the settings page and the resources card agree.
 */
fun templateSourceLabel(candidate: TemplateCandidate): String {
    sampleTemplateForSha(candidate.sha256)?.let {
        return "内置样例「${it.label}」"
    }
    val url = candidate.sourceUrl ?: return "本地导入"
    val host = try {
        URI(url).host
    } catch (e: Exception) {
        null
    }
    return host?.ifBlank { null } ?: "未知来源"
}

/** Outcome of re-fetching the stored template's own source URL. */
sealed interface TemplateUpdateCheck {
    /** No stored custom template, or it has no source URL to re-check. */
    data object NoSource : TemplateUpdateCheck

    /** Source still serves the exact stored bytes. Nothing staged. */
    data class UpToDate(val sha256: String) : TemplateUpdateCheck

    /**
     * Source serves different bytes. [candidate] is staged for
     * preview by [TemplateManager.checkForUpdate] and is NEVER
     * auto-enabled; enabling still needs the explicit tap bound to
     * the previewed hash. [wasPinned] warns that the stored template
     * had a SHA-256 pin (or verified signature) that the new bytes
     * do not carry — the user must eyeball the new hash.
     */
    data class UpdateAvailable(
        val candidate: TemplateCandidate,
        val currentSha256: String,
        val wasPinned: Boolean,
    ) : TemplateUpdateCheck

    /** Re-fetch failed/was rejected; stored template untouched. */
    data class Rejected(val reason: String) : TemplateUpdateCheck
}

object TemplateUpdateChecker {

    /**
     * Pure decision: compare a freshly fetched candidate against the
     * stored one. Same hash = up to date; any difference = update
     * available (never an in-place swap).
     */
    fun decide(
        current: TemplateCandidate,
        fetched: TemplateCandidate,
    ): TemplateUpdateCheck =
        if (fetched.sha256 == current.sha256) {
            TemplateUpdateCheck.UpToDate(current.sha256)
        } else {
            TemplateUpdateCheck.UpdateAvailable(
                candidate = fetched,
                currentSha256 = current.sha256,
                wasPinned = current.pinnedSha256 != null ||
                    current.signatureVerified,
            )
        }

    /**
     * Re-fetch [current]'s source URL through the same https/SSRF
     * fetch policy as a fresh template. The old pin/signature are
     * deliberately NOT re-applied: changed bytes would always fail
     * the old pin, making updates impossible; instead the new bytes
     * are staged for preview with [TemplateUpdateCheck.UpdateAvailable.wasPinned]
     * set so the UI can warn. Nothing here enables anything.
     */
    fun check(
        current: TemplateCandidate?,
        transport: TemplateTransport,
    ): TemplateUpdateCheck {
        val url = current?.sourceUrl ?: return TemplateUpdateCheck.NoSource
        return when (val result = TemplateFetcher.fetch(url, transport)) {
            is TemplateFetchResult.Ok -> decide(current, result.candidate)
            is TemplateFetchResult.Rejected ->
                TemplateUpdateCheck.Rejected(result.reason)
        }
    }
}

/**
 * File import/export guards (SAF in the settings page). Imported
 * bytes pass the same [TemplateFetcher.validateBody] gate as fetched
 * or pasted templates, then stage -> preview -> explicit enable;
 * the type guards here only reject obviously-wrong files early with
 * a clear reason (content validation remains the real gate).
 */
object TemplateFileImport {
    val ALLOWED_EXTENSIONS = setOf("html", "htm", "txt")
    val ALLOWED_MIME_TYPES = setOf(
        "text/html", "text/plain", "application/xhtml+xml",
        "application/octet-stream",
    )

    /**
     * Validate picked-file metadata + bytes. [fileName] / [mimeType]
     * may be null (some providers report neither); when present and
     * clearly not a template text file, reject before parsing.
     */
    fun validate(
        fileName: String?,
        mimeType: String?,
        bytes: ByteArray,
        pinnedSha256: String? = null,
        ed25519PublicKeyBase64: String? = null,
        signatureBase64: String? = null,
    ): TemplateFetchResult {
        if (bytes.isEmpty()) {
            return TemplateFetchResult.Rejected("empty template file")
        }
        if (bytes.size > TemplateLimits.MAX_SOURCE_BYTES) {
            return TemplateFetchResult.Rejected(
                "template file ${bytes.size} bytes exceeds " +
                    "${TemplateLimits.MAX_SOURCE_BYTES}",
            )
        }
        val ext = fileName?.substringAfterLast('.', "")
            ?.lowercase()?.ifEmpty { null }
        if (ext != null && ext !in ALLOWED_EXTENSIONS) {
            return TemplateFetchResult.Rejected("template file type not allowed")
        }
        val mime = mimeType?.substringBefore(';')?.trim()?.lowercase()
            ?.ifEmpty { null }
        if (mime != null && mime !in ALLOWED_MIME_TYPES) {
            return TemplateFetchResult.Rejected("template file type not allowed")
        }
        return TemplateFetcher.validateBody(
            bytes, null, pinnedSha256,
            ed25519PublicKeyBase64, signatureBase64,
        )
    }

    /** Suggested export file name, derived from the content hash. */
    fun exportFileName(candidate: TemplateCandidate): String =
        "cf-template-${candidate.sha256.take(12)}.html"

    /**
     * Export bytes: the stored custom HTML exactly as-is, so
     * re-importing the file reproduces the identical SHA-256.
     */
    fun exportBytes(candidate: TemplateCandidate): ByteArray =
        candidate.html.toByteArray(Charsets.UTF_8)
}
