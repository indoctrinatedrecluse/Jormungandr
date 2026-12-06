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

package org.jormungandr.dataframe.webapp

import org.jormungandr.dataframe.model.DataFrame
import org.jormungandr.dataframe.model.DataTypeCategory

enum class WebAppFramework(val displayName: String, val defaultFileName: String) {
    STREAMLIT("Streamlit Web Dashboard", "streamlit_app.py"),
    GRADIO("Gradio Interactive ML Playground", "gradio_app.py")
}

/**
 * Turnkey 1-Click Interactive Web App & Dashboard Generator.
 * Creates production-ready Streamlit and Gradio web applications directly from DataFrames and ML models.
 */
object InteractiveWebAppGeneratorService {

    /**
     * Generates a comprehensive Streamlit dashboard script for a DataFrame.
     */
    fun generateStreamlitDashboard(
        df: DataFrame,
        appName: String = "Interactive Data Intelligence Dashboard",
        modelName: String? = null,
        targetCol: String? = null,
        featureCols: List<String> = emptyList()
    ): String {
        val escPy = org.jormungandr.core.util.SecurityEscaper::escapePythonString
        val safeAppName = escPy(appName)
        val safeModelName = escPy(modelName ?: "")
        val safeTargetCol = escPy(targetCol ?: "")
        val numericCols = df.columns.filter { it.category == DataTypeCategory.FLOAT || it.category == DataTypeCategory.INTEGER }.map { it.name }
        val categoricalCols = df.columns.filter { it.category == DataTypeCategory.STRING || it.category == DataTypeCategory.BOOLEAN }.map { it.name }
        val qualityScore = runCatching {
            org.jormungandr.dataframe.quality.DataQualityProfilerService.analyzeQuality(df).overallHealthScore
        }.getOrDefault(100.0)
        val qualityScoreStr = String.format(java.util.Locale.ROOT, "%.1f%%", qualityScore)

        val filterSnippet = if (categoricalCols.isNotEmpty()) {
            val catEsc = escPy(categoricalCols.first())
            """
# Sidebar Dynamic Filter
st.sidebar.header("🔍 Filters & Controls")
unique_vals = sorted(df["$catEsc"].dropna().unique().tolist())
selected_vals = st.sidebar.multiselect("Filter by $catEsc:", options=unique_vals, default=unique_vals[:min(5, len(unique_vals))])
if selected_vals:
    filtered_df = df[df["$catEsc"].isin(selected_vals)]
else:
    filtered_df = df
            """.trimIndent()
        } else {
            "filtered_df = df"
        }

        val chartSnippet = if (numericCols.size >= 2) {
            val c1 = escPy(numericCols[0])
            val c2 = escPy(numericCols[1])
            """
col1, col2 = st.columns(2)
with col1:
    st.subheader("📈 Correlation Scatter")
    fig = px.scatter(filtered_df, x="$c1", y="$c2", trendline="ols", title="$c1 vs $c2", template="plotly_white")
    st.plotly_chart(fig, use_container_width=True)

with col2:
    st.subheader("📊 Distribution Histogram")
    fig2 = px.histogram(filtered_df, x="$c1", nbins=30, marginal="box", template="plotly_white")
    st.plotly_chart(fig2, use_container_width=True)
            """.trimIndent()
        } else if (numericCols.isNotEmpty()) {
            val c1 = escPy(numericCols[0])
            """
st.subheader("📊 Distribution")
fig = px.histogram(filtered_df, x="$c1", nbins=30, template="plotly_white")
st.plotly_chart(fig, use_container_width=True)
            """.trimIndent()
        } else {
            "st.info('Add numeric columns to visualize interactive charts.')"
        }

        val mlInferenceSnippet = if (!modelName.isNullOrBlank() && featureCols.isNotEmpty()) {
            val usedVars = mutableSetOf("df", "filtered_df", "st", "pd", "np", "px")
            val featurePairs = featureCols.take(6).map { f ->
                f to org.jormungandr.core.util.SecurityEscaper.sanitizePythonIdentifier(f, usedVars)
            }
            val inputsCode = featurePairs.joinToString("\n    ") { (f, varName) ->
                val fEsc = escPy(f)
                val fCol = df.columns.find { it.name == f }
                if (fCol?.category == DataTypeCategory.FLOAT || fCol?.category == DataTypeCategory.INTEGER) {
                    val colVals = df.getColumnValues(f)
                    val minV = colVals.mapNotNull { (it as? Number)?.toDouble() }.minOrNull() ?: 0.0
                    val maxV = colVals.mapNotNull { (it as? Number)?.toDouble() }.maxOrNull() ?: 100.0
                    val avgV = (minV + maxV) / 2.0
                    "$varName = st.sidebar.slider(\"$fEsc\", float(${String.format(java.util.Locale.ROOT, "%.2f", minV)}), float(${String.format(java.util.Locale.ROOT, "%.2f", maxV)}), float(${String.format(java.util.Locale.ROOT, "%.2f", avgV)}))"
                } else {
                    "$varName = st.sidebar.text_input(\"$fEsc\", \"default\")"
                }
            }
            val dictEntries = featurePairs.joinToString(", ") { (f, v) -> "\"${escPy(f)}\": $v" }
            """
# 🧠 Interactive Model Inference
st.markdown("---")
st.subheader("🧠 Live Model Inference: $safeModelName")
with st.sidebar.expander("Model Feature Inputs", expanded=True):
    $inputsCode

if st.button("⚡ Predict Output"):
    input_df = pd.DataFrame([{$dictEntries}])
    try:
        import joblib, os
        if os.path.exists("model.pkl"):
            _model = joblib.load("model.pkl")
            _pred = _model.predict(input_df)[0]
            st.success(f"🎯 Predicted $safeTargetCol: {_pred}")
        else:
            st.info(f"Prepared feature payload for model ($safeTargetCol): {input_df.to_dict(orient='records')[0]}")
    except Exception as _ex:
        st.error(f"Inference error: {_ex}")
            """.trimIndent()
        } else ""

        val fallbackRecords = df.columns.take(6).joinToString(",\n") { col ->
            val vals = df.getColumnValues(col.name).take(5).map { v ->
                when (v) {
                    null -> "None"
                    is Boolean -> if (v) "True" else "False"
                    is Number -> v.toString()
                    else -> "\"${escPy(v.toString())}\""
                }
            }
            "        \"${escPy(col.name)}\": $vals"
        }

        return """
import streamlit as st
import pandas as pd
import numpy as np
import plotly.express as px

# Streamlit App Configuration
st.set_page_config(
    page_title="$safeAppName",
    page_icon="⚡",
    layout="wide",
    initial_sidebar_state="expanded"
)

st.title("⚡ $safeAppName")
st.caption("Generated by Jörmungandr Interactive Web Studio")

# Load Data
@st.cache_data
def load_dataset():
    return pd.read_csv("dataset.csv")

try:
    df = load_dataset()
except Exception:
    st.warning("Sample DataFrame loaded into memory.")
    df = pd.DataFrame({
$fallbackRecords
    })

$filterSnippet

# Top KPI Metric Cards
kpi1, kpi2, kpi3 = st.columns(3)
kpi1.metric("Total Records", f"{len(filtered_df):,}")
kpi2.metric("Total Columns", len(filtered_df.columns))
kpi3.metric("Data Quality Score", "$qualityScoreStr")

st.markdown("---")

# Visual Charts
$chartSnippet

# Data Table Explorer
st.subheader("📋 Dataset Explorer")
st.dataframe(filtered_df, use_container_width=True)

$mlInferenceSnippet

st.markdown("---")
st.caption("Built with Jörmungandr IDE • Apache 2.0")
        """.trimIndent()
    }

    /**
     * Generates an interactive Gradio ML prediction and playground script.
     */
    fun generateGradioPlayground(
        df: DataFrame,
        appName: String = "Interactive ML Playground",
        modelName: String = "Predictive Model",
        targetCol: String? = null,
        featureCols: List<String> = emptyList()
    ): String {
        val escPy = org.jormungandr.core.util.SecurityEscaper::escapePythonString
        val effectiveFeatures = if (featureCols.isNotEmpty()) featureCols else df.columns.take(5).map { it.name }
        val safeAppName = escPy(appName)
        val safeModelName = escPy(modelName)
        val safeTarget = escPy(targetCol ?: "Target")
        val featureNamesPy = effectiveFeatures.joinToString(", ") { "\"${escPy(it)}\"" }

        val inputsList = effectiveFeatures.joinToString(", ") { f ->
            val col = df.columns.find { it.name == f }
            val fEsc = escPy(f)
            if (col?.category == DataTypeCategory.FLOAT || col?.category == DataTypeCategory.INTEGER) {
                val colVals = df.getColumnValues(f)
                val minV = colVals.mapNotNull { (it as? Number)?.toDouble() }.minOrNull() ?: 0.0
                val maxV = colVals.mapNotNull { (it as? Number)?.toDouble() }.maxOrNull() ?: 100.0
                "gr.Slider(minimum=${String.format(java.util.Locale.ROOT, "%.1f", minV)}, maximum=${String.format(java.util.Locale.ROOT, "%.1f", maxV)}, label=\"$fEsc\")"
            } else {
                "gr.Textbox(label=\"$fEsc\", value=\"Sample\")"
            }
        }

        return """
import os
import gradio as gr
import pandas as pd
import numpy as np

FEATURE_NAMES = [$featureNamesPy]

# Interactive Prediction Handler
def predict_fn(*features):
    input_df = pd.DataFrame([dict(zip(FEATURE_NAMES, features))])
    if os.path.exists("model.pkl"):
        import joblib
        model = joblib.load("model.pkl")
        pred = model.predict(input_df)[0]
        return {
            "Predicted $safeTarget": str(pred),
            "Model": "$safeModelName",
            "Source": "model.pkl"
        }
    return {
        "Prepared Inputs": input_df.to_dict(orient="records")[0],
        "Model": "$safeModelName",
        "Note": "Export or train model.pkl in the same directory to run live predictions."
    }

demo = gr.Interface(
    fn=predict_fn,
    inputs=[$inputsList],
    outputs="json",
    title="⚡ $safeAppName",
    description="Interactive ML Model inference playground generated with Jörmungandr Studio.",
    theme="soft"
)

if __name__ == "__main__":
    demo.launch(share=False)
        """.trimIndent()
    }
}
