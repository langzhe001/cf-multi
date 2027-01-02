package io.github.cfmulti.cf_multi.ui.template

import io.github.cfmulti.cf_multi.core.KvStore
import io.github.cfmulti.cf_multi.core.MiniJson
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
) {
    val isClean: Boolean
        get() = strippedTags.isEmpty() && strippedAttrs.isEmpty() &&
            strippedCss.isEmpty() && unknownPlaceholders.isEmpty()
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

    private val PLACEHOLDER = Regex("\\{\\{\\s*([A-Za-z][A-Za-z0-9_]*)\\s*\\}\\}")
    private val DATA_IMAGE = Regex(
        "^data:image/(png|jpeg|gif|webp);base64,[A-Za-z0-9+/=\\s]+$",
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
        val cssBlocks = mutableListOf<String>()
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
            // Placeholders substitute on the RAW text, then everything is
            // escaped in one pass — a value containing {{..}} or markup is
            // inert text, never re-scanned.
            var last = 0
            for (m in PLACEHOLDER.findAll(raw)) {
                body.append(escapeText(decodeEntities(raw.substring(last, m.range.first))))
                val key = m.groupValues[1]
                val value = data.values[key]
                if (key in TemplateData.ALLOWED_KEYS && value != null) {
                    body.append(escapeText(value))
                } else {
                    if (key !in TemplateData.ALLOWED_KEYS) unknownPlaceholders += key
                    // Allowlisted but absent -> empty, not an error.
                }
                last = m.range.last + 1
            }
            body.append(escapeText(decodeEntities(raw.substring(last))))
        }

        while (i < n) {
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
                    strippedTags += tag
                    if (!closing && !selfClosing && tag !in VOID_LIKE) {
                        dropDepth = 1
                        dropTag = tag
                    }
                }
                tag in UNWRAP_TAGS -> strippedTags += tag
                tag !in ALLOWED_TAGS -> strippedTags += tag // unwrap unknown
                closing -> {
                    if (tag in open) {
                        while (open.isNotEmpty()) {
                            val t = open.removeLast()
                            body.append("</").append(t).append('>')
                            if (t == tag) break
                        }
                    }
                }
                else -> {
                    val attrs = parseAttrs(attrText)
                    val kept = StringBuilder()
                    val allowed = GLOBAL_ATTRS + (TAG_ATTRS[tag] ?: emptySet()) + "style"
                    for ((name, value) in attrs) {
                        val lname = name.lowercase()
                        // Event handlers, srcdoc, formaction, xlink:href,
                        // xmlns, data-* : none are allowlisted, all strip.
                        if (lname !in allowed || lname.startsWith("on")) {
                            strippedAttrs += "$tag.$lname"
                            continue
                        }
                        if (value.contains("{{")) {
                            // Placeholders never substitute inside attributes.
                            strippedAttrs += "$tag.$lname(placeholder)"
                            continue
                        }
                        val decoded = decodeEntities(value)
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
                                } else strippedAttrs += "$tag.$lname"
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

        val css = cssBlocks.joinToString("\n").take(TemplateLimits.MAX_CSS_CHARS)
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

    private fun parseAttrs(text: String): List<Pair<String, String>> {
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
            out += name to value
        }
        return out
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
        "apos" to "'", "nbsp" to " ", "colon" to ":", "sol" to "/",
        "Tab" to "\t", "NewLine" to "\n",
    )

    /** Decode named/numeric entities so checks see what the browser sees.
     *  Unknown entities pass through and are re-escaped on emit. */
    fun decodeEntities(s: String): String {
        if (!s.contains('&')) return s
        val out = StringBuilder(s.length)
        var j = 0
        while (j < s.length) {
            val amp = s.indexOf('&', j)
            if (amp < 0) { out.append(s, j, s.length); break }
            out.append(s, j, amp)
            val semi = s.indexOf(';', amp + 1)
            if (semi < 0 || semi - amp > 12) {
                out.append('&'); j = amp + 1; continue
            }
            val body = s.substring(amp + 1, semi)
            val decoded: String? = when {
                body.startsWith("#x", true) ->
                    body.drop(2).toIntOrNull(16)?.let { codePoint(it) }
                body.startsWith("#") ->
                    body.drop(1).toIntOrNull()?.let { codePoint(it) }
                else -> NAMED_ENTITIES[body]
            }
            if (decoded == null) {
                out.append(s, amp, semi + 1)
            } else out.append(decoded)
            j = semi + 1
        }
        return out.toString()
    }

    private fun codePoint(cp: Int): String? =
        if (cp in 1..0x10FFFF && cp !in 0xD800..0xDFFF) String(Character.toChars(cp)) else null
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

    private val FORBIDDEN_VALUE = listOf(
        "expression(", "javascript:", "vbscript:", "behavior", "-moz-binding",
        "</", "<!--", "@import", "url(", // url( re-checked below for data:image
    )
    private val DATA_IMAGE_URL = Regex(
        "url\\(\\s*['\"]?data:image/(png|jpeg|gif|webp);base64,[A-Za-z0-9+/=\\s]+['\"]?\\s*\\)",
        RegexOption.IGNORE_CASE,
    )
    private val SELECTOR_OK = Regex("^[A-Za-z0-9_\\-\\.\\#\\s\\>\\+\\~\\:\\[\\]=\\\"'\\(\\)\\,\\*\\|\\^\\$]+$")

    /** Sanitize a declaration block (style attribute body). */
    fun sanitizeDeclarations(css: String): Pair<String, List<String>> {
        val dropped = linkedSetOf<String>()
        val kept = mutableListOf<String>()
        for (decl in splitTopLevel(stripComments(css), ';')) {
            val idx = decl.indexOf(':')
            if (idx < 0) {
                if (decl.isNotBlank()) dropped += decl.trim().take(40)
                continue
            }
            val prop = decl.substring(0, idx).trim().lowercase()
            var value = decl.substring(idx + 1).trim()
            if (prop !in ALLOWED_PROPS) {
                dropped += prop
                continue
            }
            // !important is allowed (templates legitimately override), but
            // strip it before value checks so it cannot hide constructs.
            val important = value.endsWith("!important", ignoreCase = true)
            if (important) value = value.dropLast("!important".length).trim()
            if (!valueOk(value)) {
                dropped += "$prop(value)"
                continue
            }
            if (prop == "position") {
                val v = value.lowercase()
                if (v == "fixed" || v == "sticky") {
                    value = "static"
                    dropped += "position:$v->static"
                } else if (v !in setOf("static", "relative", "absolute")) {
                    dropped += "position"
                    continue
                }
            }
            kept += "$prop:$value" + if (important) " !important" else ""
        }
        return kept.joinToString(";") to dropped.toList()
    }

    /** Sanitize a stylesheet (style element body). */
    fun sanitize(css: String): Pair<String, List<String>> {
        val dropped = linkedSetOf<String>()
        val out = StringBuilder()
        val src = stripComments(css)
        var j = 0
        while (j < src.length) {
            val brace = src.indexOf('{', j)
            if (brace < 0) {
                val rest = src.substring(j).trim()
                if (rest.isNotEmpty()) dropped += rest.take(40)
                break
            }
            var prelude = src.substring(j, brace).trim()
            // Statement at-rules (@import/@charset ...;) end at ';' before
            // the next rule's '{': drop those statements, keep the selector
            // that follows instead of swallowing the whole next rule.
            if (';' in prelude) {
                val parts = prelude.split(';')
                for (stmt in parts.dropLast(1)) {
                    val s = stmt.trim()
                    if (s.isNotEmpty()) {
                        dropped += s.substringBefore(' ').substringBefore('(').lowercase()
                    }
                }
                prelude = parts.last().trim()
            }
            val (block, after) = readBlock(src, brace)
            j = after
            when {
                prelude.startsWith("@media", ignoreCase = true) -> {
                    val query = prelude.drop("@media".length).trim()
                    if (QUERY_OK.matches(query)) {
                        val (inner, innerDropped) = sanitize(block)
                        dropped += innerDropped
                        if (inner.isNotBlank()) {
                            out.append("@media ").append(query)
                                .append('{').append(inner).append('}')
                        }
                    } else dropped += "@media(query)"
                }
                prelude.startsWith("@") -> dropped += prelude.substringBefore(' ')
                    .substringBefore('(').lowercase()
                prelude.isEmpty() || !SELECTOR_OK.matches(prelude) ->
                    dropped += "selector:${prelude.take(40)}"
                else -> {
                    val (decls, declDropped) = sanitizeDeclarations(block)
                    dropped += declDropped
                    if (decls.isNotBlank()) {
                        out.append(prelude).append('{').append(decls).append('}')
                    }
                }
            }
        }
        return out.toString() to dropped.toList()
    }

    private val QUERY_OK = Regex("^[A-Za-z0-9_\\-\\s\\:\\(\\)\\,\\.]+$")

    private fun valueOk(value: String): Boolean {
        if (value.isEmpty() || value.length > 8192) return false
        // Remove legitimate data:image url(...) spans, then any remaining
        // forbidden construct (incl. any other url() ) rejects the value.
        val scrubbed = DATA_IMAGE_URL.replace(value, "none")
        val lower = scrubbed.lowercase()
        return FORBIDDEN_VALUE.none { lower.contains(it) }
    }

    private fun stripComments(css: String): String {
        val out = StringBuilder(css.length)
        var j = 0
        while (j < css.length) {
            if (css.startsWith("/*", j)) {
                val end = css.indexOf("*/", j + 2)
                j = if (end < 0) css.length else end + 2
            } else {
                out.append(css[j]); j++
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
                // Resolve relative redirects against the current URL, then
                // re-validate: a redirect to http:// is rejected next loop.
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
                return TemplateFetchResult.Rejected("content-type $ct not allowed")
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
            return TemplateFetchResult.Rejected("template is not valid UTF-8")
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

    fun validateHttpsUrl(url: String): String? {
        val uri = try { URI(url) } catch (e: Exception) { return "unparseable URL" }
        if (uri.scheme?.lowercase() != "https") return "only https:// template URLs allowed"
        if (uri.host.isNullOrBlank()) return "URL has no host"
        if (uri.userInfo != null) return "URLs with embedded credentials not allowed"
        if (uri.fragment != null) return "URL fragments not allowed"
        return null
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

/** Real transport: HttpsURLConnection, manual redirects, streaming cap. */
class HttpsTemplateTransport : TemplateTransport {
    override fun get(url: String): RawResponse {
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
    fun load(): TemplateState {
        val raw = try { kv.read(KEY) } catch (e: Exception) { return TemplateState() }
            ?: return TemplateState()
        return try {
            val obj = MiniJson.parseObject(raw)
            val enabled = obj["enabledId"] as? String ?: BUILTIN_TEMPLATE_ID
            val customObj = obj["custom"] as? Map<*, *>
            val custom = customObj?.let {
                val html = it["html"] as? String ?: return@let null
                val sha = it["sha256"] as? String ?: return@let null
                // Integrity: stored body must still hash to the stored pin;
                // tampered/corrupt state falls back to builtin, never renders.
                if (TemplateFetcher.sha256Hex(html.toByteArray(Charsets.UTF_8)) != sha) {
                    return@let null
                }
                if (html.toByteArray(Charsets.UTF_8).size > TemplateLimits.MAX_SOURCE_BYTES) {
                    return@let null
                }
                TemplateCandidate(
                    id = it["id"] as? String ?: "custom",
                    sourceUrl = it["sourceUrl"] as? String,
                    html = html,
                    sha256 = sha,
                    pinnedSha256 = it["pinnedSha256"] as? String,
                    signatureVerified = it["signatureVerified"] as? Boolean ?: false,
                )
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

    fun save(state: TemplateState) {
        val custom = state.custom
        val obj = linkedMapOf<String, Any?>(
            "enabledId" to state.enabledId,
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

    companion object { const val KEY = "templates.v1" }
}

/**
 * Candidate lifecycle: stage -> preview -> explicit enable. Staging or
 * previewing NEVER changes what is enabled. Any render failure of the
 * enabled custom template falls back to builtin for that render and the
 * caller is told via [RenderOutcome.usedFallback].
 */
class TemplateManager(private val store: TemplateStore) {

    private var staged: TemplateCandidate? = null

    fun state(): TemplateState = store.load()

    fun stage(candidate: TemplateCandidate) {
        staged = candidate
    }

    fun stagedCandidate(): TemplateCandidate? = staged

    /** Render the staged candidate with sample/real data. No state change. */
    fun preview(data: TemplateData): RenderedTemplate? {
        val c = staged ?: return null
        return TemplateSanitizer.render(c.html, data)
    }

    /** Explicit user action only. Persists candidate + enabled id. */
    fun enableStaged(): Boolean {
        val c = staged ?: return false
        // Re-validate at enable time: staged bytes must still match pin.
        val check = TemplateFetcher.validateBody(
            c.html.toByteArray(Charsets.UTF_8), c.sourceUrl, c.pinnedSha256,
        )
        if (check !is TemplateFetchResult.Ok) {
            staged = null
            return false
        }
        store.save(TemplateState(enabledId = c.id, custom = c))
        staged = null
        return true
    }

    fun discardStaged() {
        staged = null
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
