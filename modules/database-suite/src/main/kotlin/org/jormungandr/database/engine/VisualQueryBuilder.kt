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

package org.jormungandr.database.engine

import org.jormungandr.core.util.SecurityEscaper
import org.jormungandr.database.model.DatabaseDialect

private fun dialectQuoteChar(dialect: DatabaseDialect): Char =
    if (dialect == DatabaseDialect.MYSQL) '`' else '"'

private fun quoteId(identifier: String, dialect: DatabaseDialect): String =
    SecurityEscaper.quoteSqlIdentifier(identifier, quoteChar = dialectQuoteChar(dialect), alwaysQuote = false)

private fun qualifiedCol(alias: String, column: String, dialect: DatabaseDialect): String {
    val qCol = quoteId(column, dialect)
    return if (alias.isNotBlank()) "${quoteId(alias, dialect)}.$qCol" else qCol
}

private fun formatSqlScalar(rawToken: String): String {
    val trimmed = rawToken.trim()
    val unwrapped = if (trimmed.length >= 2 && trimmed.startsWith("'") && trimmed.endsWith("'")) {
        trimmed.substring(1, trimmed.length - 1).replace("''", "'")
    } else {
        trimmed
    }
    return if (trimmed.matches(Regex("^-?\\d+(\\.\\d+)?$")) ||
        trimmed.equals("NULL", ignoreCase = true) ||
        trimmed.equals("TRUE", ignoreCase = true) ||
        trimmed.equals("FALSE", ignoreCase = true)
    ) {
        trimmed
    } else {
        "'${SecurityEscaper.escapeSqlStringLiteral(unwrapped)}'"
    }
}

/**
 * Represents a table referenced in a visual query.
 */
data class QueryTable(
    val tableName: String,
    val alias: String,
    val schemaName: String? = null
) {
    val qualifiedName: String
        get() = qualifiedSqlName(DatabaseDialect.SQLITE)

    fun qualifiedSqlName(dialect: DatabaseDialect): String {
        val qTable = quoteId(tableName, dialect)
        return if (schemaName.isNullOrBlank() || schemaName == "main" || schemaName == "public") {
            qTable
        } else {
            "${quoteId(schemaName, dialect)}.$qTable"
        }
    }
}

/**
 * Supported relational join types for visual query generation.
 */
enum class JoinType(val keyword: String, val shortName: String) {
    INNER("INNER JOIN", "Inner"),
    LEFT("LEFT JOIN", "Left Outer"),
    RIGHT("RIGHT JOIN", "Right Outer"),
    FULL_OUTER("FULL OUTER JOIN", "Full Outer"),
    CROSS("CROSS JOIN", "Cross")
}

/**
 * Equality or comparison condition binding two joined tables.
 */
data class JoinCondition(
    val leftTableAlias: String,
    val leftColumn: String,
    val operator: String = "=",
    val rightTableAlias: String,
    val rightColumn: String
)

/**
 * A join specification linking a new table into the query.
 */
data class QueryJoin(
    val type: JoinType,
    val table: QueryTable,
    val condition: JoinCondition? = null
)

/**
 * SQL aggregate functions.
 */
enum class AggregateFunction(val displayName: String, val sqlFunc: String?) {
    NONE("None", null),
    COUNT("COUNT", "COUNT"),
    COUNT_DISTINCT("COUNT(DISTINCT)", "COUNT(DISTINCT)"),
    SUM("SUM", "SUM"),
    AVG("AVG", "AVG"),
    MIN("MIN", "MIN"),
    MAX("MAX", "MAX")
}

/**
 * Column or projection field in the SELECT statement.
 */
data class QueryColumn(
    val tableAlias: String,
    val columnName: String,
    val outputAlias: String = "",
    val aggregate: AggregateFunction = AggregateFunction.NONE,
    val isIncluded: Boolean = true
) {
    fun toSqlExpression(dialect: DatabaseDialect = DatabaseDialect.SQLITE): String {
        val colRef = qualifiedCol(tableAlias, columnName, dialect)
        val expr = when (aggregate) {
            AggregateFunction.NONE -> colRef
            AggregateFunction.COUNT -> "COUNT($colRef)"
            AggregateFunction.COUNT_DISTINCT -> "COUNT(DISTINCT $colRef)"
            AggregateFunction.SUM -> "SUM($colRef)"
            AggregateFunction.AVG -> "AVG($colRef)"
            AggregateFunction.MIN -> "MIN($colRef)"
            AggregateFunction.MAX -> "MAX($colRef)"
        }
        return if (outputAlias.isNotBlank()) {
            "$expr AS ${quoteId(outputAlias, dialect)}"
        } else {
            expr
        }
    }
}

/**
 * Comparison operators for WHERE and HAVING filter clauses.
 */
enum class ComparisonOperator(
    val symbol: String,
    val requiresValue: Boolean = true,
    val isMultiValue: Boolean = false
) {
    EQUALS("="),
    NOT_EQUALS("!="),
    GREATER(">"),
    GREATER_EQUAL(">="),
    LESS("<"),
    LESS_EQUAL("<="),
    LIKE("LIKE"),
    NOT_LIKE("NOT LIKE"),
    ILIKE("ILIKE"),
    IN("IN", isMultiValue = true),
    NOT_IN("NOT IN", isMultiValue = true),
    IS_NULL("IS NULL", requiresValue = false),
    IS_NOT_NULL("IS NOT NULL", requiresValue = false),
    BETWEEN("BETWEEN")
}

/**
 * Boolean connectors between filter conditions.
 */
enum class LogicalOperator {
    AND, OR
}

/**
 * Filter predicate condition.
 */
data class QueryFilter(
    val tableAlias: String,
    val columnName: String,
    val operator: ComparisonOperator,
    val value: String = "",
    val connector: LogicalOperator = LogicalOperator.AND,
    val isHaving: Boolean = false
) {
    fun toSqlExpression(dialect: DatabaseDialect = DatabaseDialect.SQLITE): String {
        val colRef = qualifiedCol(tableAlias, columnName, dialect)
        if (!operator.requiresValue) {
            return "$colRef ${operator.symbol}"
        }

        val trimmedValue = value.trim()
        val formattedValue = when {
            operator == ComparisonOperator.IN || operator == ComparisonOperator.NOT_IN -> {
                val inner = if (trimmedValue.startsWith("(") && trimmedValue.endsWith(")") && trimmedValue.length >= 2) {
                    trimmedValue.substring(1, trimmedValue.length - 1)
                } else {
                    trimmedValue
                }
                val items = inner.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                val quoted = items.joinToString(", ") { item -> formatSqlScalar(item) }
                "($quoted)"
            }
            operator == ComparisonOperator.LIKE || operator == ComparisonOperator.NOT_LIKE || operator == ComparisonOperator.ILIKE -> {
                val pattern = if (trimmedValue.length >= 2 && trimmedValue.startsWith("'") && trimmedValue.endsWith("'")) {
                    trimmedValue.substring(1, trimmedValue.length - 1).replace("''", "'")
                } else {
                    trimmedValue
                }
                "'${SecurityEscaper.escapeSqlStringLiteral(pattern)}'"
            }
            operator == ComparisonOperator.BETWEEN -> {
                val parts = if (trimmedValue.contains(" AND ", ignoreCase = true)) {
                    trimmedValue.split(Regex("\\s+AND\\s+", RegexOption.IGNORE_CASE), limit = 2)
                } else if (trimmedValue.contains(",")) {
                    trimmedValue.split(",", limit = 2)
                } else {
                    listOf(trimmedValue, trimmedValue)
                }
                val left = formatSqlScalar(parts.getOrElse(0) { "" })
                val right = formatSqlScalar(parts.getOrElse(1) { "" })
                "$left AND $right"
            }
            else -> formatSqlScalar(trimmedValue)
        }

        return "$colRef ${operator.symbol} $formattedValue"
    }
}

/**
 * Sort direction for ORDER BY clause.
 */
enum class SortDirection {
    ASC, DESC
}

/**
 * Sort specification.
 */
data class QuerySort(
    val tableAlias: String,
    val columnName: String,
    val direction: SortDirection = SortDirection.ASC
)

/**
 * Full state model of a visual query.
 */
data class VisualQueryModel(
    var primaryTable: QueryTable? = null,
    val joins: MutableList<QueryJoin> = mutableListOf(),
    val columns: MutableList<QueryColumn> = mutableListOf(),
    val filters: MutableList<QueryFilter> = mutableListOf(),
    val customGroupBy: MutableList<String> = mutableListOf(),
    val sorts: MutableList<QuerySort> = mutableListOf(),
    var isDistinct: Boolean = false,
    var limit: Int = 100,
    var offset: Int = 0
) {
    fun hasAggregations(): Boolean = columns.any { it.isIncluded && it.aggregate != AggregateFunction.NONE }

    fun getAutoGroupByColumns(dialect: DatabaseDialect = DatabaseDialect.SQLITE): List<String> {
        if (!hasAggregations()) return emptyList()
        return columns.filter { it.isIncluded && it.aggregate == AggregateFunction.NONE }
            .map { qualifiedCol(it.tableAlias, it.columnName, dialect) }
            .distinct()
    }
}

/**
 * Generator engine producing clean, dialect-compliant SQL and reproducible Python scripts
 * from [VisualQueryModel].
 */
object VisualQueryGenerator {

    private val ALLOWED_JOIN_OPERATORS = setOf("=", "!=", "<>", "<", "<=", ">", ">=")

    fun generateSql(model: VisualQueryModel, dialect: DatabaseDialect = DatabaseDialect.SQLITE): String {
        val primary = model.primaryTable ?: return "-- Please select a table to begin query construction"

        val sb = StringBuilder()

        // 1. SELECT clause
        sb.append("SELECT")
        if (model.isDistinct) {
            sb.append(" DISTINCT")
        }

        val includedCols = model.columns.filter { it.isIncluded }
        if (includedCols.isEmpty()) {
            sb.append("\n    *")
        } else {
            sb.append("\n")
            includedCols.forEachIndexed { index, col ->
                sb.append("    ").append(col.toSqlExpression(dialect))
                if (index < includedCols.size - 1) {
                    sb.append(",")
                }
                sb.append("\n")
            }
        }

        // 2. FROM clause
        sb.append("FROM ")
        sb.append(primary.qualifiedSqlName(dialect))
        if (primary.alias.isNotBlank() && primary.alias != primary.tableName) {
            sb.append(" ").append(quoteId(primary.alias, dialect))
        }
        sb.append("\n")

        // 3. JOIN clauses
        for (join in model.joins) {
            sb.append(join.type.keyword).append(" ").append(join.table.qualifiedSqlName(dialect))
            if (join.table.alias.isNotBlank() && join.table.alias != join.table.tableName) {
                sb.append(" ").append(quoteId(join.table.alias, dialect))
            }

            if (join.type != JoinType.CROSS && join.condition != null) {
                val cond = join.condition
                val left = qualifiedCol(cond.leftTableAlias, cond.leftColumn, dialect)
                val right = qualifiedCol(cond.rightTableAlias, cond.rightColumn, dialect)
                val safeOp = cond.operator.trim().takeIf { it in ALLOWED_JOIN_OPERATORS } ?: "="
                sb.append(" ON ").append(left).append(" ").append(safeOp).append(" ").append(right)
            }
            sb.append("\n")
        }

        // 4. WHERE clause (non-having filters)
        val whereFilters = model.filters.filter { !it.isHaving }
        if (whereFilters.isNotEmpty()) {
            sb.append("WHERE\n")
            whereFilters.forEachIndexed { index, filter ->
                if (index == 0) {
                    sb.append("    ").append(filter.toSqlExpression(dialect)).append("\n")
                } else {
                    sb.append("    ").append(filter.connector.name).append(" ")
                        .append(filter.toSqlExpression(dialect)).append("\n")
                }
            }
        }

        // 5. GROUP BY clause
        val groupByCols = (model.getAutoGroupByColumns(dialect) + model.customGroupBy.map { raw ->
            if (raw.contains('.')) {
                val parts = raw.split('.', limit = 2)
                qualifiedCol(parts[0], parts[1], dialect)
            } else {
                quoteId(raw, dialect)
            }
        }).distinct()
        if (groupByCols.isNotEmpty()) {
            sb.append("GROUP BY ")
            sb.append(groupByCols.joinToString(", "))
            sb.append("\n")
        }

        // 6. HAVING clause
        val havingFilters = model.filters.filter { it.isHaving }
        if (havingFilters.isNotEmpty()) {
            sb.append("HAVING\n")
            havingFilters.forEachIndexed { index, filter ->
                if (index == 0) {
                    sb.append("    ").append(filter.toSqlExpression(dialect)).append("\n")
                } else {
                    sb.append("    ").append(filter.connector.name).append(" ")
                        .append(filter.toSqlExpression(dialect)).append("\n")
                }
            }
        }

        // 7. ORDER BY clause
        if (model.sorts.isNotEmpty()) {
            sb.append("ORDER BY ")
            val sortClauses = model.sorts.map { sort ->
                val colRef = qualifiedCol(sort.tableAlias, sort.columnName, dialect)
                "$colRef ${sort.direction.name}"
            }
            sb.append(sortClauses.joinToString(", "))
            sb.append("\n")
        }

        // 8. LIMIT and OFFSET pagination
        if (model.limit > 0) {
            when (dialect) {
                DatabaseDialect.ORACLE_PLSQL -> {
                    if (model.offset > 0) {
                        sb.append("OFFSET ${model.offset} ROWS FETCH NEXT ${model.limit} ROWS ONLY;\n")
                    } else {
                        sb.append("FETCH FIRST ${model.limit} ROWS ONLY;\n")
                    }
                }
                DatabaseDialect.CASSANDRA -> {
                    sb.append("LIMIT ${model.limit};\n")
                }
                else -> {
                    sb.append("LIMIT ${model.limit}")
                    if (model.offset > 0) {
                        sb.append(" OFFSET ${model.offset}")
                    }
                    sb.append(";\n")
                }
            }
        } else {
            sb.append(";\n")
        }

        return sb.toString().trimEnd()
    }

    /**
     * Generates reproducible Python / Pandas pipeline code performing equivalent operations.
     */
    fun generatePandasCode(model: VisualQueryModel): String {
        val primary = model.primaryTable ?: return "# Select a table to generate pandas code"
        val sb = StringBuilder()
        sb.append("import pandas as pd\n\n")
        sb.append("# 1. Load primary table\n")
        val primarySql = SecurityEscaper.escapePythonString("SELECT * FROM ${primary.qualifiedSqlName(DatabaseDialect.SQLITE)}")
        sb.append("df = pd.read_sql(\"$primarySql\", con=engine)\n")

        val usedVarNames = mutableSetOf("df")
        for (join in model.joins) {
            val cond = join.condition
            val how = when (join.type) {
                JoinType.INNER -> "inner"
                JoinType.LEFT -> "left"
                JoinType.RIGHT -> "right"
                JoinType.FULL_OUTER -> "outer"
                JoinType.CROSS -> "cross"
            }
            val joinVar = "df_${SecurityEscaper.sanitizePythonIdentifier(join.table.alias, usedVarNames)}"
            val joinSql = SecurityEscaper.escapePythonString("SELECT * FROM ${join.table.qualifiedSqlName(DatabaseDialect.SQLITE)}")
            sb.append("\n# Join ${join.table.tableName} ($how)\n")
            sb.append("$joinVar = pd.read_sql(\"$joinSql\", con=engine)\n")
            if (cond != null && join.type != JoinType.CROSS) {
                val lCol = SecurityEscaper.escapePythonString(cond.leftColumn)
                val rCol = SecurityEscaper.escapePythonString(cond.rightColumn)
                sb.append("df = df.merge(\n")
                sb.append("    $joinVar,\n")
                sb.append("    how='$how',\n")
                sb.append("    left_on='$lCol',\n")
                sb.append("    right_on='$rCol'\n")
                sb.append(")\n")
            } else {
                sb.append("df = df.merge($joinVar, how='$how')\n")
            }
        }

        // Filters using safe bracket indexing instead of unescaped df.query string injection
        val whereFilters = model.filters.filter { !it.isHaving }
        if (whereFilters.isNotEmpty()) {
            sb.append("\n# Apply filters\n")
            val maskExprs = whereFilters.map { f ->
                val colEsc = SecurityEscaper.escapePythonString(f.columnName)
                val numVal = f.value.trim().toDoubleOrNull()
                val pyVal = if (numVal != null) f.value.trim() else "\"${SecurityEscaper.escapePythonString(f.value.trim())}\""
                when (f.operator) {
                    ComparisonOperator.EQUALS -> "(df[\"$colEsc\"] == $pyVal)"
                    ComparisonOperator.NOT_EQUALS -> "(df[\"$colEsc\"] != $pyVal)"
                    ComparisonOperator.GREATER -> "(df[\"$colEsc\"] > $pyVal)"
                    ComparisonOperator.GREATER_EQUAL -> "(df[\"$colEsc\"] >= $pyVal)"
                    ComparisonOperator.LESS -> "(df[\"$colEsc\"] < $pyVal)"
                    ComparisonOperator.LESS_EQUAL -> "(df[\"$colEsc\"] <= $pyVal)"
                    ComparisonOperator.IS_NULL -> "df[\"$colEsc\"].isna()"
                    ComparisonOperator.IS_NOT_NULL -> "df[\"$colEsc\"].notna()"
                    ComparisonOperator.LIKE, ComparisonOperator.ILIKE -> {
                        val pattern = SecurityEscaper.escapePythonString(f.value.trim().replace("%", ""))
                        "df[\"$colEsc\"].astype(str).str.contains(\"$pattern\", case=${if (f.operator == ComparisonOperator.LIKE) "True" else "False"}, na=False)"
                    }
                    else -> "(df[\"$colEsc\"] == $pyVal)"
                }
            }
            sb.append("df = df[${maskExprs.joinToString(" & ")}]\n")
        }

        // Group by & Aggregations
        if (model.hasAggregations()) {
            sb.append("\n# Grouping and Aggregations\n")
            val groupCols = model.getAutoGroupByColumns().map { it.substringAfter(".").trim('"') }
            val aggCols = model.columns.filter { it.isIncluded && it.aggregate != AggregateFunction.NONE }

            val aggMap = aggCols.joinToString(", ") { col ->
                val func = when (col.aggregate) {
                    AggregateFunction.COUNT, AggregateFunction.COUNT_DISTINCT -> "count"
                    AggregateFunction.SUM -> "sum"
                    AggregateFunction.AVG -> "mean"
                    AggregateFunction.MIN -> "min"
                    AggregateFunction.MAX -> "max"
                    else -> "first"
                }
                "'${SecurityEscaper.escapePythonString(col.columnName)}': '$func'"
            }
            val groupList = groupCols.joinToString(", ") { "'${SecurityEscaper.escapePythonString(it)}'" }
            sb.append("df = df.groupby([$groupList]).agg({$aggMap}).reset_index()\n")
        }

        // Sorts
        if (model.sorts.isNotEmpty()) {
            val sortCols = model.sorts.map { "'${SecurityEscaper.escapePythonString(it.columnName)}'" }
            val ascending = model.sorts.map { it.direction == SortDirection.ASC }
            sb.append("\n# Sorting\n")
            sb.append("df = df.sort_values(by=[${sortCols.joinToString(", ")}], ascending=[${ascending.joinToString(", ")}])\n")
        }

        // Limit
        if (model.limit > 0) {
            sb.append("\n# Limit rows\n")
            sb.append("df = df.head(${model.limit})\n")
        }

        sb.append("\nprint(df.head())\n")
        return sb.toString()
    }

    /**
     * Generates instant DuckDB embedded Python script.
     */
    fun generateDuckDbPythonCode(model: VisualQueryModel): String {
        val sqlEscaped = SecurityEscaper.escapePythonString(generateSql(model, DatabaseDialect.DUCKDB))
        return """
import duckdb

conn = duckdb.connect()
sql = "$sqlEscaped"
df = conn.sql(sql).df()

print(df.info())
print(df.head())
""".trimIndent()
    }
}
