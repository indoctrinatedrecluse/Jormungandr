package org.jormungandr.jupyter.ui

/**
 * Lightweight extractor for tabular HTML data (e.g. Pandas and Polars _repr_html_ tables).
 * Converts HTML tables into structured column names, rows, and CSV format for Jörmungandr DataFrame Studio.
 */
object HtmlTableParser {

    data class ParsedTable(
        val headers: List<String>,
        val rows: List<List<String>>
    ) {
        fun toCsv(): String {
            val sb = StringBuilder()
            sb.append(headers.joinToString(",") { escapeCsv(it) }).append("\n")
            for (row in rows) {
                sb.append(row.joinToString(",") { escapeCsv(it) }).append("\n")
            }
            return sb.toString()
        }

        private fun escapeCsv(cell: String): String {
            return if (cell.contains(",") || cell.contains("\"") || cell.contains("\n")) {
                "\"" + cell.replace("\"", "\"\"") + "\""
            } else {
                cell
            }
        }
    }

    fun isHtmlTable(html: String): Boolean {
        val lower = html.lowercase()
        return lower.contains("<table") && lower.contains("</table>") && lower.contains("<tr")
    }

    fun parse(html: String): ParsedTable? {
        if (!isHtmlTable(html)) return null

        val headerRows = mutableListOf<List<String>>()
        val bodyRows = mutableListOf<List<String>>()
        var currentRow: MutableList<String>? = null
        var inCell = false
        var cellIsHeader = false
        var currentColspan = 1
        val cellBuf = StringBuilder()
        var inStyleOrScript = false
        var tableDepth = 0

        val callback = object : javax.swing.text.html.HTMLEditorKit.ParserCallback() {
            override fun handleStartTag(t: javax.swing.text.html.HTML.Tag, a: javax.swing.text.MutableAttributeSet, pos: Int) {
                val name = t.toString().lowercase()
                when (name) {
                    "table" -> tableDepth++
                    "style", "script" -> inStyleOrScript = true
                    "tr" -> if (tableDepth == 1) currentRow = mutableListOf()
                    "th", "td" -> if (tableDepth == 1 && currentRow != null) {
                        inCell = true
                        cellIsHeader = (name == "th")
                        currentColspan = (a.getAttribute(javax.swing.text.html.HTML.Attribute.COLSPAN)?.toString()?.toIntOrNull() ?: 1).coerceIn(1, 32)
                        cellBuf.setLength(0)
                    }
                }
            }

            override fun handleEndTag(t: javax.swing.text.html.HTML.Tag, pos: Int) {
                val name = t.toString().lowercase()
                when (name) {
                    "style", "script" -> inStyleOrScript = false
                    "th", "td" -> if (tableDepth == 1 && inCell) {
                        val text = cellBuf.toString().replace('\u00A0', ' ').trim()
                        repeat(currentColspan) { currentRow?.add(text) }
                        inCell = false
                    }
                    "tr" -> if (tableDepth == 1 && currentRow != null) {
                        val row = currentRow!!
                        if (row.isNotEmpty()) {
                            if (cellIsHeader && headerRows.isEmpty() && bodyRows.isEmpty()) {
                                headerRows.add(row)
                            } else {
                                bodyRows.add(row)
                            }
                        }
                        currentRow = null
                        cellIsHeader = false
                    }
                    "table" -> if (tableDepth > 0) tableDepth--
                }
            }

            override fun handleText(data: CharArray, pos: Int) {
                if (tableDepth == 1 && inCell && !inStyleOrScript) {
                    cellBuf.append(data)
                }
            }
        }

        javax.swing.text.html.parser.ParserDelegator().parse(java.io.StringReader(html), callback, true)

        if (bodyRows.isEmpty() && headerRows.isEmpty()) return null

        val rawHeaders = if (headerRows.isNotEmpty()) headerRows.first() else bodyRows.removeAt(0)
        if (bodyRows.isEmpty() && rawHeaders.isEmpty()) return null

        val normalizedHeaders = rawHeaders.mapIndexed { _, h -> if (h.isBlank()) "index" else h }
        return ParsedTable(
            headers = normalizedHeaders,
            rows = bodyRows
        )
    }
}
