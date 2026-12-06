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

package org.jormungandr.jupyter.dag

import org.jormungandr.jupyter.model.CellType
import org.jormungandr.jupyter.model.NotebookCell
import org.jormungandr.jupyter.model.NotebookModel

/**
 * Directed edge representing a variable dependency between two cells.
 */
data class DependencyEdge(
    val upstreamCellId: String,
    val downstreamCellId: String,
    val variable: String
)

/**
 * Static variable analysis for an individual notebook code cell.
 */
data class CellVariableAnalysis(
    val cellId: String,
    val cellIndex: Int,
    val executionCount: Int?,
    val definedVariables: Set<String>,
    val usedVariables: Set<String>,
    val upstreamCellIds: Set<String> = emptySet(),
    val downstreamCellIds: Set<String> = emptySet(),
    val isStale: Boolean = false
)

/**
 * Complete Directed Acyclic Graph (DAG) of notebook cell execution and variable dependencies.
 */
data class NotebookDependencyGraph(
    val cellAnalyses: Map<String, CellVariableAnalysis>,
    val edges: List<DependencyEdge>,
    val topologicalOrder: List<String>,
    val hasCycles: Boolean,
    val staleCellIds: Set<String>
) {
    fun getDownstreamCascade(cellId: String): List<String> {
        val visited = mutableSetOf<String>()
        val queue = ArrayDeque<String>()
        queue.add(cellId)

        while (queue.isNotEmpty()) {
            val curr = queue.removeFirst()
            val analysis = cellAnalyses[curr] ?: continue
            for (downstream in analysis.downstreamCellIds) {
                if (downstream !in visited && downstream != cellId) {
                    visited.add(downstream)
                    queue.add(downstream)
                }
            }
        }

        // Return downstream in topological order
        return topologicalOrder.filter { it in visited }
    }
}

/**
 * Service that analyzes Python code cells to build variable dependency graphs,
 * compute execution DAGs, detect stale outputs, and calculate topological cascades.
 */
object NotebookDependencyGraphService {

    private val PYTHON_KEYWORDS = setOf(
        "False", "None", "True", "and", "as", "assert", "async", "await", "break",
        "class", "continue", "def", "del", "elif", "else", "except", "finally",
        "for", "from", "global", "if", "import", "in", "is", "lambda", "nonlocal",
        "not", "or", "pass", "raise", "return", "try", "while", "with", "yield"
    )

    private val PYTHON_BUILTINS = setOf(
        "abs", "all", "any", "ascii", "bin", "bool", "bytearray", "bytes", "callable",
        "chr", "classmethod", "compile", "complex", "delattr", "dict", "dir", "divmod",
        "enumerate", "eval", "exec", "filter", "float", "format", "frozenset", "getattr",
        "globals", "hasattr", "hash", "help", "hex", "id", "input", "int", "isinstance",
        "issubclass", "iter", "len", "list", "locals", "map", "max", "memoryview", "min",
        "next", "object", "oct", "open", "ord", "pow", "print", "property", "range",
        "repr", "reversed", "round", "set", "setattr", "slice", "sorted", "staticmethod",
        "str", "sum", "super", "tuple", "type", "vars", "zip", "__import__", "self", "cls"
    )

    /**
     * Extracts variables defined and referenced in a Python code block,
     * ignoring string literals, comments, and member attribute lookups (`obj.attr`).
     */
    fun extractVariables(source: String): Pair<Set<String>, Set<String>> {
        val defs = mutableSetOf<String>()
        val uses = mutableSetOf<String>()
        val cleanedSource = stripStringsAndComments(source)

        val lines = cleanedSource.lines()
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isBlank() || line.startsWith("%") || line.startsWith("!")) continue

            // 1. Imports
            if (line.startsWith("import ")) {
                val importPart = line.removePrefix("import ").trim()
                for (moduleToken in importPart.split(",")) {
                    val parts = moduleToken.trim().split(Regex("""\s+as\s+"""))
                    val alias = parts.last().trim().split(".")[0]
                    if (isValidIdentifier(alias)) defs.add(alias)
                }
                continue
            }
            if (line.startsWith("from ")) {
                val match = Regex("""from\s+[\w.]+\s+import\s+(.+)""").find(line)
                if (match != null) {
                    for (token in match.groupValues[1].split(",")) {
                        val parts = token.trim().split(Regex("""\s+as\s+"""))
                        val alias = parts.last().trim()
                        if (isValidIdentifier(alias)) defs.add(alias)
                    }
                }
                continue
            }

            // 2. Function and class definitions
            if (line.startsWith("def ")) {
                val fnName = line.removePrefix("def ").takeWhile { it != '(' && it != ' ' }
                if (isValidIdentifier(fnName)) defs.add(fnName)
            } else if (line.startsWith("async def ")) {
                val fnName = line.removePrefix("async def ").takeWhile { it != '(' && it != ' ' }
                if (isValidIdentifier(fnName)) defs.add(fnName)
            } else if (line.startsWith("class ")) {
                val clsName = line.removePrefix("class ").takeWhile { it != '(' && it != ':' && it != ' ' }
                if (isValidIdentifier(clsName)) defs.add(clsName)
            }

            // 3. Walrus operator (lhs := expr) and assignments (lhs = rhs)
            Regex("""\b([a-zA-Z_][a-zA-Z0-9_]*)\s*:=""").findAll(line).forEach { m ->
                val target = m.groupValues[1]
                if (isValidIdentifier(target)) defs.add(target)
            }

            val topEqIdx = findTopLevelAssignmentEquals(line)
            if (topEqIdx > 0) {
                val left = line.substring(0, topEqIdx).trim()
                val right = line.substring(topEqIdx + 1).trim()
                if (!left.startsWith("if ") && !left.startsWith("while ") && !left.startsWith("def ")) {
                    // Only capture root targets (ignore subscript/attribute keys like df['col'] = ... or obj.attr)
                    val lhsNoDot = Regex("""(?<!\.)\b([a-zA-Z_][a-zA-Z0-9_]*)\b""").findAll(left).map { it.groupValues[1] }
                    for (token in lhsNoDot) {
                        if (isValidIdentifier(token)) defs.add(token)
                    }
                }
                // RHS references (excluding .attr accesses)
                Regex("""(?<!\.)\b([a-zA-Z_][a-zA-Z0-9_]*)\b""").findAll(right).forEach { m ->
                    val token = m.groupValues[1]
                    if (isValidIdentifier(token) && token !in defs) uses.add(token)
                }
                continue
            }

            // 4. All other lines: capture bare identifier uses (not .attr)
            Regex("""(?<!\.)\b([a-zA-Z_][a-zA-Z0-9_]*)\b""").findAll(line).forEach { m ->
                val token = m.groupValues[1]
                if (isValidIdentifier(token) && token !in defs) {
                    uses.add(token)
                }
            }
        }

        return Pair(defs, uses)
    }

    private fun findTopLevelAssignmentEquals(line: String): Int {
        var depth = 0
        for (i in line.indices) {
            when (line[i]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> if (depth > 0) depth--
                '=' -> if (depth == 0) {
                    val prev = if (i > 0) line[i - 1] else ' '
                    val next = if (i + 1 < line.length) line[i + 1] else ' '
                    if (prev !in charArrayOf('=', '!', '<', '>', ':') && next != '=') {
                        return i
                    }
                }
            }
        }
        return -1
    }

    private fun stripStringsAndComments(source: String): String {
        val sb = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            val ch = source[i]
            if (ch == '#') {
                while (i < source.length && source[i] != '\n') i++
                continue
            }
            if ((ch == '\'' || ch == '"') && i + 2 < source.length && source[i + 1] == ch && source[i + 2] == ch) {
                val quote = ch
                i += 3
                while (i < source.length) {
                    if (source[i] == '\\') { i += 2; continue }
                    if (i + 2 < source.length && source[i] == quote && source[i + 1] == quote && source[i + 2] == quote) {
                        i += 3
                        break
                    }
                    if (source[i] == '\n') sb.append('\n')
                    i++
                }
                sb.append(" \"\" ")
                continue
            }
            if (ch == '\'' || ch == '"') {
                val quote = ch
                i++
                while (i < source.length) {
                    if (source[i] == '\\') { i += 2; continue }
                    if (source[i] == quote || source[i] == '\n') {
                        if (source[i] == '\n') sb.append('\n')
                        i++
                        break
                    }
                    i++
                }
                sb.append(" \"\" ")
                continue
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    private fun isValidIdentifier(token: String): Boolean {
        return token.isNotEmpty() &&
            token !in PYTHON_KEYWORDS &&
            token !in PYTHON_BUILTINS &&
            (token[0].isLetter() || token[0] == '_')
    }

    /**
     * Builds the complete dependency graph and checks for stale execution states across the notebook.
     */
    fun buildDependencyGraph(model: NotebookModel): NotebookDependencyGraph {
        val codeCells = model.cells.filter { it.cellType == CellType.CODE }
        val rawAnalyses = mutableMapOf<String, CellVariableAnalysis>()

        // 1. Extract defs and uses per cell
        codeCells.forEachIndexed { index, cell ->
            val (defs, uses) = extractVariables(cell.source)
            rawAnalyses[cell.id] = CellVariableAnalysis(
                cellId = cell.id,
                cellIndex = index,
                executionCount = cell.executionCount,
                definedVariables = defs,
                usedVariables = uses
            )
        }

        // 2. Build edges
        val edges = mutableListOf<DependencyEdge>()
        val upstreamMap = mutableMapOf<String, MutableSet<String>>()
        val downstreamMap = mutableMapOf<String, MutableSet<String>>()

        codeCells.forEach { cell ->
            upstreamMap[cell.id] = mutableSetOf()
            downstreamMap[cell.id] = mutableSetOf()
        }

        for (downstream in codeCells) {
            val downAnalysis = rawAnalyses[downstream.id] ?: continue
            for (usedVar in downAnalysis.usedVariables) {
                // Find nearest preceding upstream cell defining this variable
                val upstream = codeCells.takeWhile { it.id != downstream.id }
                    .lastOrNull { rawAnalyses[it.id]?.definedVariables?.contains(usedVar) == true }
                if (upstream != null) {
                    edges.add(DependencyEdge(upstream.id, downstream.id, usedVar))
                    upstreamMap[downstream.id]?.add(upstream.id)
                    downstreamMap[upstream.id]?.add(downstream.id)
                }
            }
        }

        // 3. Stale output detection:
        // A cell is stale if:
        // - It has executed (executionCount != null)
        // - Any upstream cell executed after it (or has higher executionCount / null executionCount while source modified)
        val staleIds = mutableSetOf<String>()
        for (cell in codeCells) {
            val currExec = cell.executionCount
            if (currExec != null) {
                val upstreams = upstreamMap[cell.id].orEmpty()
                for (upId in upstreams) {
                    val upCell = codeCells.find { it.id == upId }
                    if (upCell != null) {
                        val upExec = upCell.executionCount
                        // If upstream executed later (higher execution count) or was never re-run after modification
                        if (upExec == null || upExec > currExec) {
                            staleIds.add(cell.id)
                            break
                        }
                    }
                }
            }
        }

        // 4. Update analyses with mapped upstreams, downstreams, and stale flags
        val finalAnalyses = mutableMapOf<String, CellVariableAnalysis>()
        for (cell in codeCells) {
            val raw = rawAnalyses[cell.id] ?: continue
            finalAnalyses[cell.id] = raw.copy(
                upstreamCellIds = upstreamMap[cell.id].orEmpty(),
                downstreamCellIds = downstreamMap[cell.id].orEmpty(),
                isStale = cell.id in staleIds
            )
        }

        // 5. Compute topological order (Kahn's algorithm)
        val inDegree = mutableMapOf<String, Int>()
        codeCells.forEach { inDegree[it.id] = upstreamMap[it.id]?.size ?: 0 }

        val queue = ArrayDeque<String>()
        codeCells.forEach { if (inDegree[it.id] == 0) queue.add(it.id) }

        val topoOrder = mutableListOf<String>()
        while (queue.isNotEmpty()) {
            val u = queue.removeFirst()
            topoOrder.add(u)
            for (v in downstreamMap[u].orEmpty()) {
                val deg = (inDegree[v] ?: 1) - 1
                inDegree[v] = deg
                if (deg == 0) {
                    queue.add(v)
                }
            }
        }

        val hasCycles = topoOrder.size < codeCells.size

        return NotebookDependencyGraph(
            cellAnalyses = finalAnalyses,
            edges = edges,
            topologicalOrder = if (hasCycles) codeCells.map { it.id } else topoOrder,
            hasCycles = hasCycles,
            staleCellIds = staleIds
        )
    }
}
