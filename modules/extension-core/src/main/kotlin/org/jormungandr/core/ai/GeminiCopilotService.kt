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

package org.jormungandr.core.ai

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.ApplicationManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jormungandr.core.util.SecurityEscaper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/**
 * Column metadata for schema-aware Gemini prompts.
 */
data class CopilotColumnInfo(
    val name: String,
    val type: String,
    val isNumeric: Boolean = false,
    val nullCount: Long = 0,
    val minVal: String? = null,
    val maxVal: String? = null,
    val sampleValues: List<String> = emptyList()
)

/**
 * Dataset or schema context provided to the copilot.
 */
data class CopilotDataContext(
    val datasetName: String,
    val columns: List<CopilotColumnInfo> = emptyList(),
    val rowCount: Long = 0,
    val targetEngine: String = "SQL", // SQL, Pandas, Polars, DuckDB, Python
    val dialect: String = "SQLite",
    val ddlSchema: String? = null
)

/**
 * Message exchange in Copilot conversation.
 */
data class CopilotMessage(
    val role: String, // "user" or "model"
    val content: String,
    val timestamp: Long = System.currentTimeMillis(),
    val extractedCode: String? = null,
    val codeLanguage: String? = null
)

/**
 * Settings and secure credential storage for Gemini AI Copilot.
 */
object GeminiCopilotSettings {

    private val MODEL_NAME_REGEX = Regex("^[a-zA-Z0-9._-]+$")
    private val credentialAttributes by lazy {
        CredentialAttributes(generateServiceName("JormungandrCopilot", "GeminiApiKey"))
    }

    @Volatile
    private var inMemoryApiKey: String? = null

    var customApiKey: String?
        get() {
            val app = runCatching { ApplicationManager.getApplication() }.getOrNull()
            if (app != null) {
                val stored = runCatching { PasswordSafe.instance.getPassword(credentialAttributes) }.getOrNull()
                if (!stored.isNullOrBlank()) return stored
            }
            return inMemoryApiKey
        }
        set(value) {
            inMemoryApiKey = value?.takeIf { it.isNotBlank() }
            val app = runCatching { ApplicationManager.getApplication() }.getOrNull()
            if (app != null) {
                runCatching {
                    val creds = value?.takeIf { it.isNotBlank() }?.let { Credentials("gemini", it) }
                    PasswordSafe.instance.set(credentialAttributes, creds)
                }
            }
        }

    @Volatile
    var selectedModel: String = "gemini-2.5-flash"
        set(value) {
            val trimmed = value.trim()
            require(MODEL_NAME_REGEX.matches(trimmed)) {
                "Invalid Gemini model identifier: $value"
            }
            field = trimmed
        }

    val activeApiKey: String?
        get() = customApiKey?.takeIf { it.isNotBlank() }
            ?: System.getenv("GEMINI_API_KEY")?.takeIf { it.isNotBlank() }
            ?: System.getProperty("gemini.api.key")?.takeIf { it.isNotBlank() }

    val hasApiKey: Boolean
        get() = activeApiKey != null
}

/**
 * In-IDE Data Science Copilot powered by Google Gemini API with fallback
 * offline semantic intelligence engine.
 */
object GeminiCopilotService {

    private val gson = Gson()
    private val httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .build()

    /**
     * Suspending copilot query safe to invoke from coroutine callers (runs HTTP on Dispatchers.IO).
     */
    suspend fun askCopilotAsync(
        userPrompt: String,
        context: CopilotDataContext? = null,
        conversationHistory: List<CopilotMessage> = emptyList()
    ): CopilotMessage = withContext(Dispatchers.IO) {
        askCopilot(userPrompt, context, conversationHistory)
    }

    /**
     * Sends a query to Gemini with automatic dataset schema context injection.
     */
    fun askCopilot(
        userPrompt: String,
        context: CopilotDataContext? = null,
        conversationHistory: List<CopilotMessage> = emptyList()
    ): CopilotMessage {
        val apiKey = GeminiCopilotSettings.activeApiKey

        return if (!apiKey.isNullOrBlank()) {
            callGeminiApi(userPrompt, apiKey, context, conversationHistory)
        } else {
            generateOfflineResponse(userPrompt, context)
        }
    }

    private fun callGeminiApi(
        userPrompt: String,
        apiKey: String,
        context: CopilotDataContext?,
        conversationHistory: List<CopilotMessage>
    ): CopilotMessage {
        val model = GeminiCopilotSettings.selectedModel
        val encodedModel = URLEncoder.encode(model, StandardCharsets.UTF_8)
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$encodedModel:generateContent"

        val systemPrompt = buildSystemPrompt(context)

        val rootJson = JsonObject()

        val systemInstruction = JsonObject()
        val systemParts = JsonArray()
        val systemPart = JsonObject()
        systemPart.addProperty("text", systemPrompt)
        systemParts.add(systemPart)
        systemInstruction.add("parts", systemParts)
        rootJson.add("systemInstruction", systemInstruction)

        val contentsArray = JsonArray()
        for (msg in conversationHistory.takeLast(6)) {
            val role = if (msg.role == "model" || msg.role == "assistant") "model" else "user"
            val turn = JsonObject()
            turn.addProperty("role", role)
            val parts = JsonArray()
            val part = JsonObject()
            part.addProperty("text", msg.content)
            parts.add(part)
            turn.add("parts", parts)
            contentsArray.add(turn)
        }

        val currentTurn = JsonObject()
        currentTurn.addProperty("role", "user")
        val curParts = JsonArray()
        val curPart = JsonObject()
        curPart.addProperty("text", userPrompt)
        curParts.add(curPart)
        currentTurn.add("parts", curParts)
        contentsArray.add(currentTurn)

        rootJson.add("contents", contentsArray)

        val genConfig = JsonObject()
        genConfig.addProperty("temperature", 0.2)
        rootJson.add("generationConfig", genConfig)

        return try {
            val request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", apiKey)
                .timeout(Duration.ofSeconds(25))
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(rootJson)))
                .build()

            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())

            if (response.statusCode() == 200) {
                val parsed = runCatching { gson.fromJson(response.body(), JsonObject::class.java) }.getOrNull()
                val candidates = parsed?.get("candidates")?.takeIf { it.isJsonArray }?.asJsonArray
                if (candidates != null && candidates.size() > 0 && candidates[0].isJsonObject) {
                    val candidate = candidates[0].asJsonObject
                    val contentObj = candidate.get("content")?.takeIf { it.isJsonObject }?.asJsonObject
                    val parts = contentObj?.get("parts")?.takeIf { it.isJsonArray }?.asJsonArray
                    val firstPart = if (parts != null && parts.size() > 0 && parts[0].isJsonObject) parts[0].asJsonObject else null
                    val text = firstPart?.get("text")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString
                        ?: "No response generated."
                    parseModelResponse(text)
                } else {
                    CopilotMessage("model", "Gemini did not return any candidates.")
                }
            } else {
                CopilotMessage(
                    "model",
                    "⚠️ Gemini API returned status ${response.statusCode()}: ${response.body().take(200)}\n\n" +
                        "*(Falling back to offline intelligence)*\n\n" +
                        generateOfflineResponse(userPrompt, context).content
                )
            }
        } catch (e: Exception) {
            CopilotMessage(
                "model",
                "⚠️ Network request to Gemini failed: ${e.message}\n\n" +
                    "*(Generated via Offline Data Intelligence Engine)*\n\n" +
                    generateOfflineResponse(userPrompt, context).content
            )
        }
    }

    private fun buildSystemPrompt(context: CopilotDataContext?): String {
        val sb = StringBuilder()
        sb.append("You are Jörmungandr Data Science Copilot, an expert AI assistant specialized in SQL, Pandas, Polars, DuckDB, Python visualization, and predictive modeling.\n")
        sb.append("Provide concise, high-quality answers with clean, ready-to-run code blocks.\n")

        if (context != null) {
            sb.append("\n### ACTIVE DATASET CONTEXT:\n")
            sb.append("- Dataset / Table Name: `${SecurityEscaper.sanitizeMarkdownCodeBlock(context.datasetName)}`\n")
            sb.append("- Total Rows: ${context.rowCount}\n")
            sb.append("- Target Engine/Dialect: ${context.dialect} (${context.targetEngine})\n")
            sb.append("- Schema & Columns:\n")
            for (col in context.columns) {
                val stats = mutableListOf<String>()
                if (col.isNumeric) stats.add("numeric")
                if (col.nullCount > 0) stats.add("nulls=${col.nullCount}")
                if (col.minVal != null) stats.add("min=${SecurityEscaper.sanitizeMarkdownCodeBlock(col.minVal)}")
                if (col.maxVal != null) stats.add("max=${SecurityEscaper.sanitizeMarkdownCodeBlock(col.maxVal)}")
                val statsStr = if (stats.isNotEmpty()) " [${stats.joinToString(", ")}]" else ""
                val sampleStr = if (col.sampleValues.isNotEmpty()) {
                    " (samples: ${col.sampleValues.take(3).joinToString(", ") { SecurityEscaper.sanitizeMarkdownCodeBlock(it) }})"
                } else ""
                sb.append("  * `${SecurityEscaper.sanitizeMarkdownCodeBlock(col.name)}` (${col.type})$statsStr$sampleStr\n")
            }
            if (!context.ddlSchema.isNullOrBlank()) {
                sb.append("- DDL Schema:\n```sql\n${SecurityEscaper.sanitizeMarkdownCodeBlock(context.ddlSchema)}\n```\n")
            }
        }

        sb.append("\nWhen providing code, format it in markdown code blocks: ```sql or ```python so the user can execute it directly.")
        return sb.toString()
    }

    /**
     * Extracts code and language from markdown formatted response.
     */
    fun parseModelResponse(text: String): CopilotMessage {
        val codeFenceRegex = Regex("```([a-zA-Z0-9_+-]+)?\\s*\\n([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
        val match = codeFenceRegex.find(text)

        val codeLang = match?.groupValues?.get(1)?.lowercase()?.takeIf { it.isNotBlank() }
        val code = match?.groupValues?.get(2)?.trim()

        return CopilotMessage(
            role = "model",
            content = text,
            extractedCode = code,
            codeLanguage = codeLang
        )
    }

    /**
     * Offline heuristic intelligence engine delivering SQL, Pandas/Polars, and
     * EDA recommendations when no API key or Internet connection is available.
     */
    fun generateOfflineResponse(userPrompt: String, context: CopilotDataContext?): CopilotMessage {
        val lower = userPrompt.lowercase()
        val rawTableName = context?.datasetName ?: "dataset"
        val sqlTable = SecurityEscaper.quoteSqlIdentifier(rawTableName)
        val pyCsvName = SecurityEscaper.escapePythonString("$rawTableName.csv")
        val cols = context?.columns ?: emptyList()
        val numericCols = cols.filter { it.isNumeric }
        val categoricalCols = cols.filter { !it.isNumeric }
        val isPolars = context?.targetEngine.equals("Polars", ignoreCase = true)

        val sb = StringBuilder()

        when {
            lower.contains("sql") || lower.contains("query") || lower.contains("select") || lower.contains("top") || lower.contains("count") -> {
                sb.append("Here is the generated SQL query for your dataset:\n\n")
                sb.append("```sql\n")
                if (lower.contains("top") || lower.contains("limit")) {
                    val orderCol = SecurityEscaper.quoteSqlIdentifier(numericCols.firstOrNull()?.name ?: cols.firstOrNull()?.name ?: "id")
                    sb.append("SELECT *\nFROM $sqlTable\nORDER BY $orderCol DESC\nLIMIT 10;\n")
                } else if (lower.contains("group by") || lower.contains("count") || lower.contains("distribution")) {
                    val groupCol = SecurityEscaper.quoteSqlIdentifier(categoricalCols.firstOrNull()?.name ?: cols.firstOrNull()?.name ?: "category")
                    sb.append("SELECT $groupCol, COUNT(*) AS count\nFROM $sqlTable\nGROUP BY $groupCol\nORDER BY count DESC\nLIMIT 20;\n")
                } else if (lower.contains("average") || lower.contains("avg") || lower.contains("sum")) {
                    val rawNum = numericCols.firstOrNull()?.name ?: "amount"
                    val numCol = SecurityEscaper.quoteSqlIdentifier(rawNum)
                    val groupCol = SecurityEscaper.quoteSqlIdentifier(categoricalCols.firstOrNull()?.name ?: "category")
                    val aliasSuffix = SecurityEscaper.sanitizePythonIdentifier(rawNum)
                    sb.append("SELECT $groupCol, AVG($numCol) AS avg_$aliasSuffix, SUM($numCol) AS total_$aliasSuffix\nFROM $sqlTable\nGROUP BY $groupCol;\n")
                } else {
                    sb.append("SELECT *\nFROM $sqlTable\nLIMIT 100;\n")
                }
                sb.append("```\n\n")
                sb.append("💡 *Tip: Click '▶ Run SQL' below to execute this query immediately.*")
            }

            lower.contains("pandas") || lower.contains("python") || lower.contains("dataframe") || lower.contains("polars") -> {
                if (isPolars || lower.contains("polars")) {
                    sb.append("Here is the Python Polars transformation pipeline:\n\n")
                    sb.append("```python\n")
                    sb.append("import polars as pl\n\n")
                    sb.append("df = pl.read_csv(\"$pyCsvName\")\n")
                    if (numericCols.isNotEmpty()) {
                        val colEsc = SecurityEscaper.escapePythonString(numericCols.first().name)
                        sb.append("filtered_df = df.filter(pl.col(\"$colEsc\") > pl.col(\"$colEsc\").median())\n")
                        if (categoricalCols.isNotEmpty()) {
                            val catEsc = SecurityEscaper.escapePythonString(categoricalCols.first().name)
                            sb.append("summary = filtered_df.group_by(\"$catEsc\").agg([pl.col(\"$colEsc\").mean().alias(\"mean\"), pl.len().alias(\"count\")])\n")
                        }
                    }
                    sb.append("print(df.head())\n")
                    sb.append("```\n")
                } else {
                    sb.append("Here is the Python Pandas transformation pipeline:\n\n")
                    sb.append("```python\n")
                    sb.append("import pandas as pd\n\n")
                    sb.append("# 1. Load data\n")
                    sb.append("df = pd.read_csv(\"$pyCsvName\")\n\n")
                    if (numericCols.isNotEmpty()) {
                        val colEsc = SecurityEscaper.escapePythonString(numericCols.first().name)
                        sb.append("# 2. Numerical aggregation & filtering\n")
                        sb.append("filtered_df = df[df[\"$colEsc\"] > df[\"$colEsc\"].median()]\n")
                        if (categoricalCols.isNotEmpty()) {
                            val catEsc = SecurityEscaper.escapePythonString(categoricalCols.first().name)
                            sb.append("summary = filtered_df.groupby(\"$catEsc\")[\"$colEsc\"].agg([\"mean\", \"count\"]).reset_index()\n")
                        }
                    }
                    sb.append("print(df.head())\n")
                    sb.append("```\n")
                }
            }

            lower.contains("plot") || lower.contains("chart") || lower.contains("visual") || lower.contains("graph") -> {
                sb.append("### Recommended Visualizations for `${SecurityEscaper.sanitizeMarkdownCodeBlock(rawTableName)}`:\n\n")
                if (numericCols.size >= 2) {
                    val x = numericCols[0].name
                    val y = numericCols[1].name
                    sb.append("1. **3D Scatter / Correlation Plot**: `$x` vs `$y`\n")
                    sb.append("2. **Distribution Histogram**: Histogram of `$x` to check skewness\n")
                }
                if (categoricalCols.isNotEmpty() && numericCols.isNotEmpty()) {
                    val cat = categoricalCols[0].name
                    val num = numericCols[0].name
                    sb.append("3. **Category Breakdown**: Bar chart of `$cat` aggregated by mean `$num`\n")
                }
                sb.append("\n```python\n")
                sb.append("import plotly.express as px\n\n")
                if (numericCols.size >= 2) {
                    val xEsc = SecurityEscaper.escapePythonString(numericCols[0].name)
                    val yEsc = SecurityEscaper.escapePythonString(numericCols[1].name)
                    sb.append("fig = px.scatter(df, x=\"$xEsc\", y=\"$yEsc\", title=\"Interactive Scatter Analysis\")\n")
                    sb.append("fig.show()\n")
                } else {
                    val cEsc = SecurityEscaper.escapePythonString(cols.firstOrNull()?.name ?: "col")
                    sb.append("fig = px.histogram(df, x=\"$cEsc\", title=\"Distribution\")\n")
                    sb.append("fig.show()\n")
                }
                sb.append("```\n")
            }

            lower.contains("clean") || lower.contains("missing") || lower.contains("outlier") || lower.contains("null") -> {
                sb.append("### Data Cleaning & Preprocessing Strategy for `${SecurityEscaper.sanitizeMarkdownCodeBlock(rawTableName)}`:\n\n")
                val colsWithNulls = cols.filter { it.nullCount > 0 }
                if (colsWithNulls.isNotEmpty()) {
                    sb.append("- **Missing Values**: Detected null values in ${colsWithNulls.joinToString { "`${it.name}` (${it.nullCount})" }}.\n")
                    sb.append("  * Recommendation: Use median imputation for skewed numerical variables, or mode for categorical features.\n")
                } else {
                    sb.append("- **Missing Values**: Dataset has 0 missing values reported in metadata.\n")
                }
                if (numericCols.isNotEmpty()) {
                    sb.append("- **Outliers**: Inspect `${numericCols.first().name}` via IQR clipping (1.5 × IQR bounds) to prevent distortion in modeling.\n")
                }
                sb.append("\n```python\n")
                sb.append("# Robust Cleaning Pipeline\n")
                sb.append("df_clean = df.drop_duplicates()\n")
                if (numericCols.isNotEmpty()) {
                    val colEsc = SecurityEscaper.escapePythonString(numericCols.first().name)
                    sb.append("q1, q3 = df_clean[\"$colEsc\"].quantile([0.25, 0.75])\n")
                    sb.append("iqr = q3 - q1\n")
                    sb.append("df_clean = df_clean[(df_clean[\"$colEsc\"] >= q1 - 1.5 * iqr) & (df_clean[\"$colEsc\"] <= q3 + 1.5 * iqr)]\n")
                }
                sb.append("```\n")
            }

            else -> {
                sb.append("I can assist with natural language queries, SQL generation, Pandas code, and data science workflows for `${SecurityEscaper.sanitizeMarkdownCodeBlock(rawTableName)}`.\n\n")
                sb.append("- **Columns**: ${cols.joinToString { "`${it.name}` (${it.type})" }}\n")
                sb.append("- **Total Records**: ${context?.rowCount ?: 0}\n\n")
                sb.append("Try asking:\n")
                sb.append("- *\"Show me top 10 records sorted by ${numericCols.firstOrNull()?.name ?: "column"}\"*\n")
                sb.append("- *\"Group by ${categoricalCols.firstOrNull()?.name ?: "category"} and calculate average\"*\n")
                sb.append("- *\"Generate a machine learning training pipeline\"*\n")
            }
        }

        sb.append("\n\n*(⚡ Generated via Offline Data Intelligence Engine. Set `GEMINI_API_KEY` for multi-turn Gemini 2.5 LLM reasoning)*")

        return parseModelResponse(sb.toString())
    }
}
