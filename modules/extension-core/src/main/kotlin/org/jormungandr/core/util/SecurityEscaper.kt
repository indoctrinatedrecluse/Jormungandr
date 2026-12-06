/*
 * Copyright (c) 2025-2026 indoctrinatedrecluse
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.jormungandr.core.util

import java.net.InetAddress
import java.net.URI

/**
 * Shared escaping, sanitization, and URL/input validation helpers used across Jörmungandr modules.
 */
object SecurityEscaper {

    private val PYTHON_KEYWORDS = setOf(
        "False", "None", "True", "and", "as", "assert", "async", "await",
        "break", "class", "continue", "def", "del", "elif", "else", "except",
        "finally", "for", "from", "global", "if", "import", "in", "is",
        "lambda", "nonlocal", "not", "or", "pass", "raise", "return", "try",
        "while", "with", "yield"
    )

    private val SAFE_IDENT_REGEX = Regex("^[a-zA-Z_][a-zA-Z0-9_]*$")
    private val HEX_COLOR_REGEX = Regex("^#([0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")
    private val BASE64_REGEX = Regex("^[A-Za-z0-9+/=\\r\\n]+$")

    /**
     * Escapes text for safe embedding in HTML/XML text nodes and double- or single-quoted attributes.
     */
    fun escapeHtml(text: String): String {
        if (text.isEmpty()) return ""
        val sb = StringBuilder(text.length + 16)
        for (ch in text) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&#39;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Escapes content for embedding inside a Python double- or single-quoted string literal (without outer quotes).
     */
    fun escapePythonString(value: String): String {
        val sb = StringBuilder(value.length + 8)
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\'' -> sb.append("\\'")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                else -> {
                    if (ch.code < 0x20 || ch.code == 0x7F) {
                        sb.append("\\u%04x".format(ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        return sb.toString()
    }

    /**
     * Produces a valid, non-keyword Python identifier, deduplicating against [usedIdentifiers] if provided.
     */
    fun sanitizePythonIdentifier(raw: String, usedIdentifiers: MutableSet<String>? = null): String {
        var base = raw.replace(Regex("[^a-zA-Z0-9_]"), "_").trim('_')
        if (base.isEmpty()) base = "field"
        if (base.first().isDigit()) base = "col_$base"
        if (base in PYTHON_KEYWORDS) base = "${base}_col"

        if (usedIdentifiers == null) return base
        var candidate = base
        var suffix = 2
        while (!usedIdentifiers.add(candidate)) {
            candidate = "${base}_$suffix"
            suffix++
        }
        return candidate
    }

    /**
     * Quotes a SQL identifier safely. Simple alphanumeric/underscore identifiers are preserved when
     * [alwaysQuote] is false, otherwise double-quoted (or backtick-quoted for MySQL).
     */
    fun quoteSqlIdentifier(name: String, quoteChar: Char = '"', alwaysQuote: Boolean = false): String {
        val cleaned = name.replace("\u0000", "")
        if (!alwaysQuote && SAFE_IDENT_REGEX.matches(cleaned)) {
            return cleaned
        }
        val q = quoteChar.toString()
        return "$q${cleaned.replace(q, "$q$q")}$q"
    }

    /**
     * Escapes a SQL single-quoted string literal (without outer quotes).
     */
    fun escapeSqlStringLiteral(value: String): String {
        return value.replace("\u0000", "").replace("'", "''")
    }

    /**
     * Escapes JSON text so it cannot break out of an HTML <script> tag (e.g. `</script>` or U+2028/U+2029).
     */
    fun escapeJsonForHtmlScript(json: String): String {
        return json
            .replace("</", "<\\/")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
    }

    /**
     * Escapes a CSV field per RFC 4180 and neutralizes spreadsheet formula prefixes (`=`, `+`, `-`, `@`, `\t`, `\r`).
     */
    fun escapeCsvCell(value: String, neutralizeFormulas: Boolean = true): String {
        val safeVal = if (neutralizeFormulas && value.isNotEmpty() && value[0] in charArrayOf('=', '+', '-', '@', '\t', '\r')) {
            "'$value"
        } else {
            value
        }
        val needsQuotes = safeVal.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        return if (needsQuotes) {
            "\"${safeVal.replace("\"", "\"\"")}\""
        } else {
            safeVal
        }
    }

    /**
     * Neutralizes triple backticks so untrusted text cannot break out of Markdown fenced blocks.
     */
    fun sanitizeMarkdownCodeBlock(text: String): String {
        return text.replace("```", "'''")
    }

    /**
     * Validates a CSS hex color token (`#RGB`, `#RRGGBB`, or `#RRGGBBAA`).
     */
    fun isValidCssColor(value: String): Boolean = HEX_COLOR_REGEX.matches(value.trim())

    /**
     * Validates Base64 image/media payloads against strict character set.
     */
    fun isValidBase64(value: String): Boolean = value.isNotBlank() && BASE64_REGEX.matches(value.trim())

    /**
     * Sanitizes untrusted rich HTML output (e.g., Pandas tables / display_data HTML) by removing
     * executable script/embed tags, inline event handler attributes (`on*`), and `javascript:`/`vbscript:` URIs.
     */
    fun sanitizeRichOutputHtml(html: String): String {
        if (html.isBlank()) return ""
        var clean = html
        // Remove dangerous container elements and their contents
        clean = clean.replace(
            Regex("<\\s*(script|iframe|object|embed|applet|base|meta|link|form)\\b[^>]*>[\\s\\S]*?<\\s*/\\s*\\1\\s*>", RegexOption.IGNORE_CASE),
            ""
        )
        // Remove standalone/self-closing dangerous elements
        clean = clean.replace(
            Regex("<\\s*(script|iframe|object|embed|applet|base|meta|link|form)\\b[^>]*/?>", RegexOption.IGNORE_CASE),
            ""
        )
        // Strip inline event handlers (onload, onclick, onerror, etc.)
        clean = clean.replace(
            Regex("""\s+on[a-zA-Z0-9_-]+\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>]+)""", RegexOption.IGNORE_CASE),
            ""
        )
        // Neutralize javascript:, vbscript:, and data:text/html URIs in href/src/action/formaction
        clean = clean.replace(
            Regex("""(href|src|action|formaction|xlink:href)\s*=\s*(["']?)\s*(?:javascript:|vbscript:|data:text/html)[^"'\s>]*\2""", RegexOption.IGNORE_CASE),
            """$1=$2#$2"""
        )
        return clean
    }

    /**
     * Validates an HTTP/HTTPS URI and checks against link-local / cloud metadata SSRF targets.
     */
    fun validateHttpUri(rawUrl: String, blockLinkLocal: Boolean = true): Result<URI> = runCatching {
        val uri = URI.create(rawUrl.trim())
        val scheme = uri.scheme?.lowercase()
        require(scheme == "http" || scheme == "https") {
            "Unsupported URL scheme '$scheme': only http and https are allowed."
        }
        val host = uri.host
        require(!host.isNullOrBlank()) {
            "URL must specify a valid host."
        }
        if (blockLinkLocal) {
            val addrs = InetAddress.getAllByName(host)
            for (addr in addrs) {
                require(!addr.isLinkLocalAddress && !addr.isMulticastAddress) {
                    "Blocked restricted network target address for host '$host'."
                }
            }
        }
        uri
    }
}
