package org.jormungandr.dataframe.ml.checkpoint

import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import java.awt.*
import java.awt.datatransfer.StringSelection
import java.io.File
import javax.swing.*
import javax.swing.border.EmptyBorder
import javax.swing.border.LineBorder
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.DefaultTableModel

/**
 * Flagship deep learning and AI/ML model checkpoint viewer panel.
 * Provides tensor dictionary inspection, neural architecture graph visualization,
 * and copyable PyTorch/Safetensors/ONNX loading snippets.
 */
class ModelCheckpointViewerPanel(
    val project: Project? = null,
    val checkpointFile: File
) : JPanel(BorderLayout(0, 8)) {

    constructor(checkpointFile: File) : this(null, checkpointFile)

    private val inspectionResult: CheckpointInspectionResult = ModelCheckpointInspector.inspectFile(checkpointFile)
    private val searchField = JBTextField()
    private val tableModel = DefaultTableModel(
        arrayOf("Tensor Name", "Shape", "DType", "Parameters", "Memory Size", "Category"),
        0
    )
    private val tensorTable = JBTable(tableModel)

    init {
        border = EmptyBorder(8, 12, 8, 12)
        background = Color(250, 250, 250)

        buildUi()
        populateTable("")
    }

    private fun buildUi() {
        // 1. Top Header Banner
        val header = JPanel(BorderLayout(12, 4)).apply {
            isOpaque = true
            background = Color(245, 247, 250)
            border = BorderFactory.createCompoundBorder(
                LineBorder(Color(220, 225, 230), 1, true),
                EmptyBorder(10, 14, 10, 14)
            )
        }

        val titlePanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            val hLabel = JBLabel("🧠 ${inspectionResult.fileName}").apply {
                font = font.deriveFont(Font.BOLD, 15f)
            }
            val subLabel = JBLabel(inspectionResult.architectureSummary).apply {
                font = font.deriveFont(Font.PLAIN, 11f)
                foreground = Color(100, 110, 120)
            }
            add(hLabel)
            add(Box.createVerticalStrut(2))
            add(subLabel)
        }
        header.add(titlePanel, BorderLayout.WEST)

        val badgesPanel = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply { isOpaque = false }
        badgesPanel.add(createBadge(inspectionResult.format.displayName, Color(235, 245, 255), Color(38, 139, 210)))
        badgesPanel.add(createBadge("📦 ${formatBytes(inspectionResult.fileSizeBytes)}", Color(240, 240, 240), Color(80, 80, 80)))
        val formattedParams = formatParamCount(inspectionResult.totalParameters)
        badgesPanel.add(createBadge("⚡ $formattedParams Parameters", Color(230, 245, 230), Color(46, 125, 50)))
        header.add(badgesPanel, BorderLayout.EAST)

        add(header, BorderLayout.NORTH)

        // 2. Tabbed Studio
        val tabbedPane = JTabbedPane()
        tabbedPane.addTab("📊 Tensor Weights (${inspectionResult.tensors.size})", buildTensorsTab())
        tabbedPane.addTab("🕸️ Neural Architecture Graph", buildGraphTab())
        tabbedPane.addTab("📋 Code Generator & Loader Snippets", buildSnippetsTab())

        add(tabbedPane, BorderLayout.CENTER)
    }

    private fun buildTensorsTab(): JComponent {
        val panel = JPanel(BorderLayout(0, 6)).apply {
            isOpaque = false
            border = EmptyBorder(6, 0, 0, 0)
        }

        // Search Bar
        val searchBar = JPanel(BorderLayout(6, 0)).apply { isOpaque = false }
        searchField.emptyText.text = "Filter tensors by layer name or category (e.g. 'q_proj', 'mlp', 'attention')..."
        searchField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = applyFilter()
            override fun removeUpdate(e: DocumentEvent?) = applyFilter()
            override fun changedUpdate(e: DocumentEvent?) = applyFilter()
            private fun applyFilter() = populateTable(searchField.text.trim())
        })
        searchBar.add(JLabel("🔍 Search:"), BorderLayout.WEST)
        searchBar.add(searchField, BorderLayout.CENTER)
        panel.add(searchBar, BorderLayout.NORTH)

        // Table
        tensorTable.apply {
            font = Font(Font.MONOSPACED, Font.PLAIN, 11)
            rowHeight = 24
            setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        }

        val scroll = JBScrollPane(tensorTable).apply {
            border = LineBorder(Color(220, 220, 220), 1)
        }
        panel.add(scroll, BorderLayout.CENTER)

        return panel
    }

    private fun populateTable(filter: String) {
        tableModel.rowCount = 0
        val query = filter.lowercase()

        val matching = inspectionResult.tensors.filter {
            query.isEmpty() || it.name.lowercase().contains(query) || it.layerType.lowercase().contains(query)
        }

        for (t in matching) {
            val shapeStr = t.shape.joinToString(", ", "[", "]")
            val paramsStr = formatNumber(t.parameterCount)
            val sizeStr = formatBytes(t.sizeBytes)
            tableModel.addRow(arrayOf(t.name, shapeStr, t.dtype, paramsStr, sizeStr, t.layerType))
        }
    }

    private fun buildGraphTab(): JComponent {
        val panel = JPanel(BorderLayout()).apply {
            background = Color(253, 246, 227) // Solarized Cream background
            border = LineBorder(Color(220, 215, 200), 1)
        }

        val canvas = NeuralGraphCanvas(inspectionResult.tensors)
        val scroll = JBScrollPane(canvas).apply {
            border = null
        }
        panel.add(scroll, BorderLayout.CENTER)
        return panel
    }

    private fun buildSnippetsTab(): JComponent {
        val panel = JPanel(BorderLayout(0, 10)).apply {
            isOpaque = false
            border = EmptyBorder(10, 8, 10, 8)
        }

        val codeArea = JTextArea().apply {
            isEditable = false
            font = Font(Font.MONOSPACED, Font.PLAIN, 12)
            background = Color(248, 249, 250)
            foreground = Color(33, 37, 41)
            text = generateLoadingCode()
            caretPosition = 0
        }

        val scroll = JBScrollPane(codeArea).apply {
            border = LineBorder(Color(220, 220, 220), 1)
        }

        val toolbar = JPanel(FlowLayout(FlowLayout.RIGHT)).apply { isOpaque = false }
        val copyBtn = JButton("📋 Copy Python Code to Clipboard").apply {
            isFocusPainted = false
            font = font.deriveFont(Font.BOLD, 11f)
            addActionListener {
                val selection = StringSelection(codeArea.text)
                Toolkit.getDefaultToolkit().systemClipboard.setContents(selection, selection)
                JOptionPane.showMessageDialog(this@ModelCheckpointViewerPanel, "Code snippet copied to clipboard!")
            }
        }
        toolbar.add(copyBtn)

        panel.add(toolbar, BorderLayout.NORTH)
        panel.add(scroll, BorderLayout.CENTER)
        return panel
    }

    private fun generateLoadingCode(): String {
        val fileName = checkpointFile.name.replace("\n", " ").replace("\r", " ")
        val safePath = org.jormungandr.core.util.SecurityEscaper.escapePythonString(
            checkpointFile.absolutePath.replace("\\", "/")
        )

        return """
            # ==============================================================================
            # Jörmungandr AI/ML Model Loader: $fileName
            # Format: ${inspectionResult.format.displayName}
            # Total Parameters: ${formatParamCount(inspectionResult.totalParameters)}
            # ==============================================================================

            # --- Option A: Hugging Face Safetensors (Zero-Copy) ---
            from safetensors.torch import load_file
            import torch

            weights_dict = load_file("$safePath")
            print(f"Loaded {len(weights_dict)} tensors into PyTorch state dict!")

            # Example: Inspect first tensor
            first_key = list(weights_dict.keys())[0]
            print(f"Sample tensor '{first_key}': shape={weights_dict[first_key].shape}, dtype={weights_dict[first_key].dtype}")


            # --- Option B: PyTorch Native Loading ---
            # checkpoint = torch.load("$safePath", map_location="cpu")
            # model.load_state_dict(checkpoint)


            # --- Option C: ONNX Runtime (CPU & CUDA Acceleration) ---
            import onnxruntime as ort

            # session = ort.InferenceSession("$safePath", providers=["CUDAExecutionProvider", "CPUExecutionProvider"])
            # input_name = session.get_inputs()[0].name
            # outputs = session.run(None, {input_name: input_data})
        """.trimIndent()
    }

    private fun createBadge(text: String, bg: Color, fg: Color): JLabel {
        return JLabel(text).apply {
            font = font.deriveFont(Font.BOLD, 10f)
            isOpaque = true
            background = bg
            foreground = fg
            border = BorderFactory.createCompoundBorder(
                LineBorder(fg, 1, true),
                EmptyBorder(2, 6, 2, 6)
            )
        }
    }

    private fun formatBytes(bytes: Long): String {
        return when {
            bytes >= 1_000_000_000L -> "%.2f GB".format(bytes / 1_000_000_000.0)
            bytes >= 1_000_000L -> "%.2f MB".format(bytes / 1_000_000.0)
            bytes >= 1_000L -> "%.2f KB".format(bytes / 1_000.0)
            else -> "$bytes B"
        }
    }

    private fun formatParamCount(params: Long): String {
        return when {
            params >= 1_000_000_000L -> "%.2fB".format(params / 1_000_000_000.0)
            params >= 1_000_000L -> "%.2fM".format(params / 1_000_000.0)
            params >= 1_000L -> "%.2fK".format(params / 1_000.0)
            else -> "$params"
        }
    }

    private fun formatNumber(n: Long): String = "%,d".format(n)

    /**
     * Canvas rendering a dynamic layered DAG grouped directly from the parsed checkpoint tensors.
     */
    private class NeuralGraphCanvas(private val tensors: List<TensorMetadata>) : JPanel() {

        private data class StageBlock(
            val title: String,
            val subtitle: String,
            val accent: Color
        )

        private val stageBlocks: List<StageBlock> = buildStageBlocks(tensors)

        init {
            val height = maxOf(420, 60 + stageBlocks.size * 68)
            preferredSize = Dimension(820, height)
            background = Color(253, 246, 227)
        }

        private fun buildStageBlocks(allTensors: List<TensorMetadata>): List<StageBlock> {
            if (allTensors.isEmpty()) return emptyList()

            val palette = mapOf(
                "Embedding Layer" to Color(38, 139, 210),
                "Self-Attention" to Color(42, 161, 152),
                "MLP Feed-Forward" to Color(181, 137, 0),
                "Layer Normalization" to Color(108, 113, 196),
                "Convolutional" to Color(203, 75, 22),
                "Output / Prediction Head" to Color(220, 50, 47),
                "Bias Vector" to Color(133, 153, 0)
            )

            // Group tensors by structural prefix (e.g. model.layers.0, conv1, encoder, etc.) in traversal order
            val grouped = linkedMapOf<String, MutableList<TensorMetadata>>()
            for (t in allTensors) {
                val parts = t.name.split('.', '/')
                val groupKey = when {
                    parts.size >= 3 && parts[2].toIntOrNull() != null -> parts.take(3).joinToString(".")
                    parts.size >= 2 && parts[1].toIntOrNull() != null -> parts.take(2).joinToString(".")
                    parts.size >= 2 -> parts.first()
                    else -> t.layerType
                }
                grouped.getOrPut(groupKey) { mutableListOf() }.add(t)
            }

            return grouped.entries.take(18).map { (groupName, groupTensors) ->
                val params = groupTensors.sumOf { it.parameterCount }
                val primaryType = groupTensors.groupingBy { it.layerType }.eachCount().maxByOrNull { it.value }?.key
                    ?: "Linear / Weight Tensor"
                val accent = palette[primaryType] ?: Color(88, 110, 117)
                val paramStr = when {
                    params >= 1_000_000L -> String.format(java.util.Locale.ROOT, "%.2fM", params / 1_000_000.0)
                    params >= 1_000L -> String.format(java.util.Locale.ROOT, "%.1fK", params / 1_000.0)
                    else -> "$params"
                }
                val shapePreview = groupTensors.firstOrNull()?.shape?.joinToString("x", "[", "]") ?: "[]"
                StageBlock(
                    title = "$groupName  (${groupTensors.size} tensor${if (groupTensors.size == 1) "" else "s"})",
                    subtitle = "$primaryType • $paramStr params • sample shape $shapePreview",
                    accent = accent
                )
            }
        }

        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            val g2 = g as? Graphics2D ?: return
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)

            val startX = 40
            val blockWidth = 360
            val blockHeight = 50
            val gapY = 18

            if (stageBlocks.isEmpty()) {
                g2.color = Color(88, 110, 117)
                g2.font = font.deriveFont(Font.BOLD, 13f)
                g2.drawString("No layer tensors could be parsed from this checkpoint.", 40, 60)
                return
            }

            var currentY = 30
            for (i in stageBlocks.indices) {
                val block = stageBlocks[i]

                if (i > 0) {
                    g2.color = Color(180, 175, 160)
                    g2.stroke = BasicStroke(2f)
                    val ax = startX + blockWidth / 2
                    g2.drawLine(ax, currentY - gapY, ax, currentY)
                    g2.fillPolygon(intArrayOf(ax - 4, ax + 4, ax), intArrayOf(currentY - 6, currentY - 6, currentY), 3)
                }

                g2.color = Color.WHITE
                g2.fillRoundRect(startX, currentY, blockWidth, blockHeight, 8, 8)
                g2.color = block.accent
                g2.stroke = BasicStroke(1.5f)
                g2.drawRoundRect(startX, currentY, blockWidth, blockHeight, 8, 8)
                g2.fillRoundRect(startX, currentY, 8, blockHeight, 8, 8)

                g2.color = Color(7, 54, 66)
                g2.font = font.deriveFont(Font.BOLD, 11.5f)
                g2.drawString(block.title, startX + 16, currentY + 21)

                g2.color = Color(88, 110, 117)
                g2.font = font.deriveFont(Font.PLAIN, 10.5f)
                g2.drawString(block.subtitle, startX + 16, currentY + 38)

                currentY += blockHeight + gapY
            }

            val noteX = startX + blockWidth + 40
            g2.color = Color(88, 110, 117)
            g2.font = font.deriveFont(Font.BOLD, 12f)
            g2.drawString("Checkpoint Graph Telemetry", noteX, 45)
            g2.font = font.deriveFont(Font.PLAIN, 11f)
            g2.drawString("• Weight tensors indexed: ${tensors.size}", noteX, 70)
            g2.drawString("• Parameter groups shown: ${stageBlocks.size}", noteX, 90)
            val totalP = tensors.sumOf { it.parameterCount }
            g2.drawString("• Total parameters: %,d".format(java.util.Locale.ROOT, totalP), noteX, 110)
        }
    }
}
