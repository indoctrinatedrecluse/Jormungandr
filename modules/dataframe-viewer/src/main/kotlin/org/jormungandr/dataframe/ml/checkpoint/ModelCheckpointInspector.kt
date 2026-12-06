package org.jormungandr.dataframe.ml.checkpoint

import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.ZipFile

/**
 * Supported deep learning and machine learning model checkpoint formats.
 */
enum class CheckpointFormat(val displayName: String, val badgeColorHex: String) {
    SAFETENSORS("Hugging Face Safetensors", "#FFD21E"),
    ONNX("Open Neural Network Exchange (ONNX)", "#005CED"),
    PYTORCH("PyTorch Checkpoint (.pt / .pth)", "#EE4C2C"),
    KERAS_HDF5("Keras / HDF5 (.h5)", "#D00000"),
    GENERIC_BINARY("Binary Weights Checkpoint", "#6C757D")
}

/**
 * Metadata descriptor for an individual tensor weight or bias parameter layer.
 */
data class TensorMetadata(
    val name: String,
    val shape: List<Long>,
    val dtype: String,
    val parameterCount: Long,
    val sizeBytes: Long,
    val layerType: String
)

/**
 * Holistic model inspection result containing architecture summary, parameter tally,
 * and per-layer tensor weights breakdown.
 */
data class CheckpointInspectionResult(
    val format: CheckpointFormat,
    val fileName: String,
    val fileSizeBytes: Long,
    val totalParameters: Long,
    val tensors: List<TensorMetadata>,
    val metadata: Map<String, String>,
    val architectureSummary: String
)

/**
 * Binary-format inspector for deep learning model checkpoints (.safetensors, .onnx, .pt, .pth, .h5).
 * Reads Safetensors JSON headers, ONNX ModelProto protobuf messages, PyTorch ZIP/Pickle archives,
 * and HDF5 superblocks/attributes without unsafe deserialization or heap bloat.
 */
object ModelCheckpointInspector {

    private val HDF5_SIGNATURE = byteArrayOf(0x89.toByte(), 0x48, 0x44, 0x46, 0x0D, 0x0A, 0x1A, 0x0A)
    private const val MAX_METADATA_READ_BYTES = 32 * 1024 * 1024

    fun inspectFile(file: File): CheckpointInspectionResult {
        val extension = file.extension.lowercase(Locale.ROOT)
        return when {
            extension == "safetensors" -> inspectSafetensors(file)
            extension == "onnx" -> inspectOnnx(file)
            extension in listOf("pt", "pth") -> inspectPyTorch(file)
            extension in listOf("h5", "hdf5") -> inspectKerasHdf5(file)
            else -> inspectGeneric(file)
        }
    }

    private fun inspectSafetensors(file: File): CheckpointInspectionResult {
        if (!file.exists() || file.length() < 8) {
            return createFallbackResult(file, CheckpointFormat.SAFETENSORS, "Empty or invalid Safetensors file")
        }

        return try {
            RandomAccessFile(file, "r").use { raf ->
                val headerSizeBytes = ByteArray(8)
                raf.readFully(headerSizeBytes)
                val headerLength = ByteBuffer.wrap(headerSizeBytes).order(ByteOrder.LITTLE_ENDIAN).long

                if (headerLength <= 0 || headerLength > 100_000_000L || headerLength > file.length() - 8) {
                    return createFallbackResult(file, CheckpointFormat.SAFETENSORS, "Invalid Safetensors header length")
                }

                val headerBytes = ByteArray(headerLength.toInt())
                raf.readFully(headerBytes)
                val headerJson = String(headerBytes, StandardCharsets.UTF_8)

                val root = JsonParser.parseString(headerJson).asJsonObject
                val tensors = mutableListOf<TensorMetadata>()
                val metadata = mutableMapOf<String, String>()

                for ((key, elem) in root.entrySet()) {
                    if (key == "__metadata__" && elem.isJsonObject) {
                        for ((mKey, mVal) in elem.asJsonObject.entrySet()) {
                            if (mVal.isJsonPrimitive) metadata[mKey] = mVal.asString
                        }
                    } else if (elem.isJsonObject) {
                        val tensorObj = elem.asJsonObject
                        val dtype = tensorObj.get("dtype")?.takeIf { it.isJsonPrimitive }?.asString ?: "F32"
                        val shape = mutableListOf<Long>()
                        tensorObj.get("shape")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach {
                            if (it.isJsonPrimitive) shape.add(it.asLong)
                        }

                        val paramCount = if (shape.isEmpty()) 1L else shape.fold(1L) { acc, d -> acc * d }
                        val tensorBytes = paramCount * bytesPerDtype(dtype)
                        tensors.add(TensorMetadata(key, shape, dtype, paramCount, tensorBytes, categorizeLayer(key)))
                    }
                }

                val totalParams = tensors.sumOf { it.parameterCount }
                CheckpointInspectionResult(
                    format = CheckpointFormat.SAFETENSORS,
                    fileName = file.name,
                    fileSizeBytes = file.length(),
                    totalParameters = totalParams,
                    tensors = tensors,
                    metadata = metadata,
                    architectureSummary = generateArchitectureSummary(tensors, totalParams)
                )
            }
        } catch (e: Exception) {
            createFallbackResult(file, CheckpointFormat.SAFETENSORS, "Safetensors parsing error: ${e.message}")
        }
    }

    // -------------------------------------------------------------------------
    // Real ONNX Protobuf Wire Decoder (onnx.ModelProto)
    // -------------------------------------------------------------------------

    private fun inspectOnnx(file: File): CheckpointInspectionResult {
        if (!file.exists() || file.length() < 8L) {
            return createFallbackResult(file, CheckpointFormat.ONNX, "Empty or missing ONNX file")
        }

        return try {
            val readLen = minOf(file.length(), MAX_METADATA_READ_BYTES.toLong()).toInt()
            val bytes = ByteArray(readLen)
            RandomAccessFile(file, "r").use { it.readFully(bytes) }

            val metadata = linkedMapOf<String, String>()
            val tensors = mutableListOf<TensorMetadata>()
            val opCounts = linkedMapOf<String, Int>()
            var graphName = ""
            var validFieldsSeen = 0

            decodeProtobuf(bytes, 0, bytes.size) { fieldNum, wireType, varintVal, sliceStart, sliceEnd ->
                when (fieldNum) {
                    1 -> if (wireType == 0) { metadata["ir_version"] = varintVal.toString(); validFieldsSeen++ }
                    2 -> if (wireType == 2) { metadata["producer_name"] = sliceStr(bytes, sliceStart, sliceEnd); validFieldsSeen++ }
                    3 -> if (wireType == 2) { metadata["producer_version"] = sliceStr(bytes, sliceStart, sliceEnd); validFieldsSeen++ }
                    4 -> if (wireType == 2) {
                        val d = sliceStr(bytes, sliceStart, sliceEnd)
                        if (d.isNotEmpty()) metadata["domain"] = d
                    }
                    5 -> if (wireType == 0) { metadata["model_version"] = varintVal.toString(); validFieldsSeen++ }
                    7 -> if (wireType == 2) { // GraphProto
                        validFieldsSeen++
                        decodeProtobuf(bytes, sliceStart, sliceEnd) { gf, gWt, _, gStart, gEnd ->
                            when (gf) {
                                1 -> if (gWt == 2) { // NodeProto
                                    decodeProtobuf(bytes, gStart, gEnd) { nf, nWt, _, nStart, nEnd ->
                                        if (nf == 4 && nWt == 2) {
                                            val op = sliceStr(bytes, nStart, nEnd)
                                            if (op.isNotBlank()) opCounts[op] = (opCounts[op] ?: 0) + 1
                                        }
                                    }
                                }
                                2 -> if (gWt == 2) graphName = sliceStr(bytes, gStart, gEnd)
                                5 -> if (gWt == 2) { // TensorProto initializer
                                    parseOnnxTensorProto(bytes, gStart, gEnd)?.let { tensors.add(it) }
                                }
                                11 -> if (gWt == 2) { // input ValueInfoProto
                                    parseOnnxValueInfoName(bytes, gStart, gEnd)?.let {
                                        metadata.putIfAbsent("input", it)
                                    }
                                }
                                12 -> if (gWt == 2) { // output ValueInfoProto
                                    parseOnnxValueInfoName(bytes, gStart, gEnd)?.let {
                                        metadata.putIfAbsent("output", it)
                                    }
                                }
                            }
                        }
                    }
                    8 -> if (wireType == 2) { // OperatorSetIdProto
                        decodeProtobuf(bytes, sliceStart, sliceEnd) { of, oWt, oVal, _, _ ->
                            if (of == 2 && oWt == 0) metadata["opset_version"] = oVal.toString()
                        }
                    }
                }
            }

            if (graphName.isNotBlank()) metadata["graph_name"] = graphName
            if (opCounts.isNotEmpty()) {
                metadata["operators"] = opCounts.entries.sortedByDescending { it.value }.take(6)
                    .joinToString(", ") { "${it.key}(${it.value})" }
            }

            if (validFieldsSeen == 0 && tensors.isEmpty()) {
                return createFallbackResult(file, CheckpointFormat.ONNX, "No valid ONNX protobuf ModelProto header found")
            }

            val totalParams = tensors.sumOf { it.parameterCount }
            val summary = if (tensors.isNotEmpty()) {
                generateArchitectureSummary(tensors, totalParams)
            } else {
                "ONNX graph${if (graphName.isNotBlank()) " '$graphName'" else ""} parsed (${opCounts.values.sum()} ops; no inline initializers)."
            }

            CheckpointInspectionResult(
                format = CheckpointFormat.ONNX,
                fileName = file.name,
                fileSizeBytes = file.length(),
                totalParameters = totalParams,
                tensors = tensors,
                metadata = metadata,
                architectureSummary = summary
            )
        } catch (e: Exception) {
            createFallbackResult(file, CheckpointFormat.ONNX, "ONNX parsing error: ${e.message ?: "Malformed protobuf"}")
        }
    }

    private fun parseOnnxTensorProto(bytes: ByteArray, start: Int, end: Int): TensorMetadata? {
        val dims = mutableListOf<Long>()
        var dataTypeCode = 1
        var name = ""
        var rawDataSize = 0L

        decodeProtobuf(bytes, start, end) { fieldNum, wireType, varintVal, sliceStart, sliceEnd ->
            when (fieldNum) {
                1 -> {
                    if (wireType == 0) dims.add(varintVal)
                    else if (wireType == 2) { // packed repeated int64
                        var p = sliceStart
                        while (p < sliceEnd) {
                            val (v, nextP) = readPbVarint(bytes, p, sliceEnd)
                            dims.add(v)
                            p = nextP
                        }
                    }
                }
                2 -> if (wireType == 0) dataTypeCode = varintVal.toInt()
                8 -> if (wireType == 2) name = sliceStr(bytes, sliceStart, sliceEnd)
                9 -> if (wireType == 2) rawDataSize = (sliceEnd - sliceStart).toLong()
            }
        }

        if (name.isBlank() && dims.isEmpty()) return null
        val dtype = onnxDataTypeName(dataTypeCode)
        val paramCount = if (dims.isEmpty()) 1L else dims.fold(1L) { acc, d -> acc * d.coerceAtLeast(1L) }
        val sizeBytes = if (rawDataSize > 0L) rawDataSize else paramCount * bytesPerDtype(dtype)
        return TensorMetadata(
            name = name.ifBlank { "initializer" },
            shape = dims,
            dtype = dtype,
            parameterCount = paramCount,
            sizeBytes = sizeBytes,
            layerType = categorizeLayer(name)
        )
    }

    private fun parseOnnxValueInfoName(bytes: ByteArray, start: Int, end: Int): String? {
        var found: String? = null
        decodeProtobuf(bytes, start, end) { f, wt, _, sStart, sEnd ->
            if (f == 1 && wt == 2) found = sliceStr(bytes, sStart, sEnd)
        }
        return found
    }

    private inline fun decodeProtobuf(
        bytes: ByteArray,
        start: Int,
        end: Int,
        onField: (fieldNum: Int, wireType: Int, varintVal: Long, sliceStart: Int, sliceEnd: Int) -> Unit
    ) {
        var pos = start
        while (pos < end) {
            val (tag, nextPos) = readPbVarint(bytes, pos, end)
            if (tag <= 0L || nextPos <= pos) break
            pos = nextPos
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07L).toInt()
            when (wireType) {
                0 -> {
                    val (v, np) = readPbVarint(bytes, pos, end)
                    onField(fieldNum, wireType, v, pos, np)
                    pos = np
                }
                1 -> {
                    if (pos + 8 > end) break
                    onField(fieldNum, wireType, 0L, pos, pos + 8)
                    pos += 8
                }
                2 -> {
                    val (len, np) = readPbVarint(bytes, pos, end)
                    if (len < 0 || np + len > end) break
                    val sliceEnd = (np + len.toInt()).coerceAtMost(end)
                    onField(fieldNum, wireType, len, np, sliceEnd)
                    pos = sliceEnd
                }
                5 -> {
                    if (pos + 4 > end) break
                    onField(fieldNum, wireType, 0L, pos, pos + 4)
                    pos += 4
                }
                else -> break
            }
        }
    }

    private fun readPbVarint(bytes: ByteArray, start: Int, end: Int): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var pos = start
        while (pos < end && shift < 64) {
            val b = bytes[pos++].toInt() and 0xFF
            result = result or ((b.toLong() and 0x7FL) shl shift)
            if ((b and 0x80) == 0) break
            shift += 7
        }
        return result to pos
    }

    private fun sliceStr(bytes: ByteArray, start: Int, end: Int): String {
        val len = (end - start).coerceAtLeast(0)
        if (len == 0 || start < 0 || start + len > bytes.size) return ""
        return String(bytes, start, len, StandardCharsets.UTF_8)
    }

    private fun onnxDataTypeName(code: Int): String = when (code) {
        1 -> "FLOAT32"
        2 -> "UINT8"
        3 -> "INT8"
        4 -> "UINT16"
        5 -> "INT16"
        6 -> "INT32"
        7 -> "INT64"
        8 -> "STRING"
        9 -> "BOOL"
        10 -> "FLOAT16"
        11 -> "FLOAT64"
        12 -> "UINT32"
        13 -> "UINT64"
        16 -> "BFLOAT16"
        else -> "TENSOR($code)"
    }

    // -------------------------------------------------------------------------
    // Real PyTorch (.pt / .pth) ZIP & Safe Pickle Metadata Extractor
    // -------------------------------------------------------------------------

    private data class StorageRef(val dtype: String, val key: String, val numel: Long)

    private fun inspectPyTorch(file: File): CheckpointInspectionResult {
        if (!file.exists() || file.length() < 16L) {
            return createFallbackResult(file, CheckpointFormat.PYTORCH, "Empty or invalid PyTorch checkpoint")
        }

        val magic = ByteArray(4)
        RandomAccessFile(file, "r").use { it.readFully(magic) }
        val isZip = magic[0] == 'P'.code.toByte() && magic[1] == 'K'.code.toByte()
        if (!isZip) {
            return createFallbackResult(file, CheckpointFormat.PYTORCH, "Unrecognized PyTorch checkpoint (expected ZIP archive)")
        }

        return try {
            val tensors = mutableListOf<TensorMetadata>()
            val metadata = linkedMapOf<String, String>()
            val storageSizes = linkedMapOf<String, Long>()
            var pklBytes: ByteArray? = null
            var entryCount = 0

            ZipFile(file).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements() && entryCount < 20_000) {
                    val entry = entries.nextElement()
                    entryCount++
                    if (entry.isDirectory) continue
                    val name = entry.name
                    if ((name.endsWith("data.pkl") || name.endsWith("constants.pkl")) && entry.size in 1..MAX_METADATA_READ_BYTES) {
                        pklBytes = zip.getInputStream(entry).use { it.readAllBytes() }
                        metadata["pickle_entry"] = name
                    } else if (name.endsWith("/version") || name == "version") {
                        zip.getInputStream(entry).use {
                            metadata["pytorch_archive_version"] = String(it.readAllBytes(), StandardCharsets.UTF_8).trim()
                        }
                    } else if (name.contains("/data/")) {
                        val key = name.substringAfterLast('/')
                        if (entry.size > 0L) storageSizes[key] = entry.size
                    }
                }
            }

            metadata["archive_entries"] = entryCount.toString()
            metadata["storage_blobs"] = storageSizes.size.toString()

            pklBytes?.let { parsePyTorchPickleTensors(it, storageSizes, tensors) }

            if (tensors.isEmpty() && storageSizes.isNotEmpty()) {
                storageSizes.entries.forEach { (blobKey, byteSize) ->
                    tensors.add(
                        TensorMetadata(
                            name = "storage_blob.$blobKey",
                            shape = listOf(byteSize / 4L),
                            dtype = "RAW_STORAGE",
                            parameterCount = byteSize / 4L,
                            sizeBytes = byteSize,
                            layerType = "Raw Tensor Storage"
                        )
                    )
                }
            }

            if (tensors.isEmpty()) {
                return createFallbackResult(file, CheckpointFormat.PYTORCH, "PyTorch archive contained no parseable tensor state_dict")
            }

            val totalParams = tensors.sumOf { it.parameterCount }
            CheckpointInspectionResult(
                format = CheckpointFormat.PYTORCH,
                fileName = file.name,
                fileSizeBytes = file.length(),
                totalParameters = totalParams,
                tensors = tensors,
                metadata = metadata,
                architectureSummary = generateArchitectureSummary(tensors, totalParams)
            )
        } catch (e: Exception) {
            createFallbackResult(file, CheckpointFormat.PYTORCH, "PyTorch archive read error: ${e.message}")
        }
    }

    /**
     * Passive, non-executing Pickle opcode scanner for PyTorch `data.pkl` state_dicts.
     * Extracts `_rebuild_tensor_v2(storage, offset, shape, stride, requires_grad, hooks)` metadata
     * bound to OrderedDict keys without instantiating classes.
     */
    private fun parsePyTorchPickleTensors(
        pkl: ByteArray,
        storageSizes: Map<String, Long>,
        outTensors: MutableList<TensorMetadata>
    ) {
        val stack = ArrayDeque<Any?>()
        val memo = HashMap<Int, Any?>()
        val mark = Object()
        var pos = 0

        fun popUntilMark(): List<Any?> {
            val items = mutableListOf<Any?>()
            while (stack.isNotEmpty()) {
                val top = stack.removeLast()
                if (top === mark) break
                items.add(top)
            }
            return items.reversed()
        }

        while (pos < pkl.size) {
            val op = pkl[pos++].toInt() and 0xFF
            when (op) {
                0x80 -> pos += 1 // PROTO
                0x95 -> pos += 8 // FRAME
                0x28 -> stack.addLast(mark) // MARK
                0x2E -> break // STOP
                0x4E -> stack.addLast(null) // NONE
                0x88 -> stack.addLast(true) // NEWTRUE
                0x89 -> stack.addLast(false) // NEWFALSE
                0x4A -> { // BININT
                    if (pos + 4 > pkl.size) break
                    stack.addLast(ByteBuffer.wrap(pkl, pos, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong())
                    pos += 4
                }
                0x4B -> { // BININT1
                    if (pos >= pkl.size) break
                    stack.addLast((pkl[pos++].toInt() and 0xFF).toLong())
                }
                0x4D -> { // BININT2
                    if (pos + 2 > pkl.size) break
                    stack.addLast((ByteBuffer.wrap(pkl, pos, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF).toLong())
                    pos += 2
                }
                0x8A -> { // LONG1
                    if (pos >= pkl.size) break
                    val len = pkl[pos++].toInt() and 0xFF
                    if (pos + len > pkl.size) break
                    var v = 0L
                    for (i in 0 until minOf(len, 8)) {
                        v = v or ((pkl[pos + i].toLong() and 0xFFL) shl (8 * i))
                    }
                    stack.addLast(v)
                    pos += len
                }
                0x8C, 0x55 -> { // SHORT_BINUNICODE / SHORT_BINSTRING
                    if (pos >= pkl.size) break
                    val len = pkl[pos++].toInt() and 0xFF
                    if (pos + len > pkl.size) break
                    stack.addLast(String(pkl, pos, len, StandardCharsets.UTF_8))
                    pos += len
                }
                0x58, 0x8D -> { // BINUNICODE / BINUNICODE8
                    if (op == 0x58) {
                        if (pos + 4 > pkl.size) break
                        val len = ByteBuffer.wrap(pkl, pos, 4).order(ByteOrder.LITTLE_ENDIAN).int
                        pos += 4
                        if (len < 0 || pos + len > pkl.size) break
                        stack.addLast(String(pkl, pos, len, StandardCharsets.UTF_8))
                        pos += len
                    } else {
                        if (pos + 8 > pkl.size) break
                        val len = ByteBuffer.wrap(pkl, pos, 8).order(ByteOrder.LITTLE_ENDIAN).long.toInt()
                        pos += 8
                        if (len < 0 || pos + len > pkl.size) break
                        stack.addLast(String(pkl, pos, len, StandardCharsets.UTF_8))
                        pos += len
                    }
                }
                0x63 -> { // GLOBAL (newline-terminated module\nname\n)
                    val mEnd = pkl.indexOfByte(0x0A, pos)
                    if (mEnd < 0) break
                    val mod = String(pkl, pos, mEnd - pos, StandardCharsets.US_ASCII)
                    val nEnd = pkl.indexOfByte(0x0A, mEnd + 1)
                    if (nEnd < 0) break
                    val fn = String(pkl, mEnd + 1, nEnd - mEnd - 1, StandardCharsets.US_ASCII)
                    pos = nEnd + 1
                    stack.addLast("$mod.$fn")
                }
                0x93 -> { // STACK_GLOBAL
                    val fn = stack.removeLastOrNull()?.toString().orEmpty()
                    val mod = stack.removeLastOrNull()?.toString().orEmpty()
                    stack.addLast("$mod.$fn")
                }
                0x71 -> { // BINPUT
                    if (pos >= pkl.size) break
                    memo[pkl[pos++].toInt() and 0xFF] = stack.lastOrNull()
                }
                0x72 -> { // LONG_BINPUT
                    if (pos + 4 > pkl.size) break
                    val key = ByteBuffer.wrap(pkl, pos, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    pos += 4
                    memo[key] = stack.lastOrNull()
                }
                0x94 -> { // MEMOIZE
                    memo[memo.size] = stack.lastOrNull()
                }
                0x68 -> { // BINGET
                    if (pos >= pkl.size) break
                    stack.addLast(memo[pkl[pos++].toInt() and 0xFF])
                }
                0x6A -> { // LONG_BINGET
                    if (pos + 4 > pkl.size) break
                    val key = ByteBuffer.wrap(pkl, pos, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    pos += 4
                    stack.addLast(memo[key])
                }
                0x29 -> stack.addLast(emptyList<Any?>()) // EMPTY_TUPLE
                0x85 -> { val a = stack.removeLastOrNull(); stack.addLast(listOf(a)) } // TUPLE1
                0x86 -> { val b = stack.removeLastOrNull(); val a = stack.removeLastOrNull(); stack.addLast(listOf(a, b)) } // TUPLE2
                0x87 -> { val c = stack.removeLastOrNull(); val b = stack.removeLastOrNull(); val a = stack.removeLastOrNull(); stack.addLast(listOf(a, b, c)) } // TUPLE3
                0x74 -> stack.addLast(popUntilMark()) // TUPLE
                0x5D -> stack.addLast(mutableListOf<Any?>()) // EMPTY_LIST
                0x7D -> stack.addLast(linkedMapOf<String, Any?>()) // EMPTY_DICT
                0x51 -> { // BINPERSID -> storage tuple ('storage', storageType, key, loc, numel)
                    val spec = stack.removeLastOrNull() as? List<*>
                    val dtypeRaw = spec?.getOrNull(1)?.toString().orEmpty()
                    val storageKey = spec?.getOrNull(2)?.toString().orEmpty()
                    val numel = (spec?.getOrNull(4) as? Number)?.toLong() ?: 0L
                    val dtype = mapTorchStorageDtype(dtypeRaw)
                    stack.addLast(StorageRef(dtype, storageKey, numel))
                }
                0x52 -> { // REDUCE(fn, argsTuple)
                    val args = stack.removeLastOrNull() as? List<*>
                    val fn = stack.removeLastOrNull()?.toString().orEmpty()
                    if (fn.contains("_rebuild_tensor")) {
                        val storage = args?.getOrNull(0) as? StorageRef
                        val shapeList = (args?.getOrNull(2) as? List<*>)
                            ?.mapNotNull { (it as? Number)?.toLong() } ?: emptyList()
                        val paramCount = if (shapeList.isEmpty()) (storage?.numel ?: 0L)
                        else shapeList.fold(1L) { acc, d -> acc * d.coerceAtLeast(1L) }
                        val dtype = storage?.dtype ?: "torch.float32"
                        val sizeBytes = storage?.key?.let { storageSizes[it] } ?: (paramCount * bytesPerDtype(dtype))
                        stack.addLast(TensorMetadata("", shapeList, dtype, paramCount, sizeBytes, "Tensor"))
                    } else if (fn.contains("OrderedDict")) {
                        val map = linkedMapOf<String, Any?>()
                        val entries = args?.firstOrNull() as? List<*>
                        entries?.forEach { pair ->
                            val tuple = pair as? List<*> ?: return@forEach
                            val key = tuple.getOrNull(0)?.toString() ?: return@forEach
                            val value = tuple.getOrNull(1)
                            if (value is TensorMetadata) {
                                outTensors.add(value.copy(name = key, layerType = categorizeLayer(key)))
                            }
                            map[key] = value
                        }
                        stack.addLast(map)
                    } else {
                        stack.addLast(args)
                    }
                }
                0x73 -> { // SETITEM (dict, k, v)
                    val v = stack.removeLastOrNull()
                    val k = stack.removeLastOrNull()?.toString()
                    val d = stack.lastOrNull() as? MutableMap<Any?, Any?>
                    if (k != null && v is TensorMetadata && outTensors.none { it.name == k }) {
                        outTensors.add(v.copy(name = k, layerType = categorizeLayer(k)))
                    }
                    if (k != null && d != null) d[k] = v
                }
                0x75 -> { // SETITEMS (dict, mark, k, v...)
                    val items = popUntilMark()
                    val d = stack.lastOrNull() as? MutableMap<Any?, Any?>
                    var idx = 0
                    while (idx + 1 < items.size) {
                        val k = items[idx]?.toString()
                        val v = items[idx + 1]
                        if (k != null && v is TensorMetadata && outTensors.none { it.name == k }) {
                            outTensors.add(v.copy(name = k, layerType = categorizeLayer(k)))
                        }
                        if (k != null && d != null) d[k] = v
                        idx += 2
                    }
                }
                0x61 -> { // APPEND
                    val item = stack.removeLastOrNull()
                    @Suppress("UNCHECKED_CAST")
                    (stack.lastOrNull() as? MutableList<Any?>)?.add(item)
                }
                0x65 -> { // APPENDS
                    val items = popUntilMark()
                    @Suppress("UNCHECKED_CAST")
                    (stack.lastOrNull() as? MutableList<Any?>)?.addAll(items)
                }
                0x62 -> { // BUILD
                    val state = stack.removeLastOrNull()
                    if (state is Map<*, *>) {
                        state.forEach { (k, v) ->
                            val keyStr = k?.toString() ?: return@forEach
                            if (v is TensorMetadata && outTensors.none { it.name == keyStr }) {
                                outTensors.add(v.copy(name = keyStr, layerType = categorizeLayer(keyStr)))
                            }
                        }
                    }
                }
                else -> {
                    // Unsupported opcode stops passive scan safely without side effects
                    break
                }
            }
        }
    }

    private fun ByteArray.indexOfByte(target: Byte, fromIndex: Int): Int {
        for (i in fromIndex until size) {
            if (this[i] == target) return i
        }
        return -1
    }

    private fun mapTorchStorageDtype(raw: String): String = when {
        raw.contains("Half") -> "torch.float16"
        raw.contains("BFloat16") -> "torch.bfloat16"
        raw.contains("Double") -> "torch.float64"
        raw.contains("Float") -> "torch.float32"
        raw.contains("Long") -> "torch.int64"
        raw.contains("Int") -> "torch.int32"
        raw.contains("Char") -> "torch.int8"
        raw.contains("Byte") -> "torch.uint8"
        raw.contains("Bool") -> "torch.bool"
        else -> "torch.float32"
    }

    // -------------------------------------------------------------------------
    // Real HDF5 (.h5 / .hdf5) Superblock & Keras Model Metadata Reader
    // -------------------------------------------------------------------------

    private fun inspectKerasHdf5(file: File): CheckpointInspectionResult {
        if (!file.exists() || file.length() < 96L) {
            return createFallbackResult(file, CheckpointFormat.KERAS_HDF5, "Empty or invalid HDF5 file")
        }

        return try {
            val readLen = minOf(file.length(), MAX_METADATA_READ_BYTES.toLong()).toInt()
            val bytes = ByteArray(readLen)
            RandomAccessFile(file, "r").use { it.readFully(bytes) }

            if (!bytes.copyOfRange(0, 8).contentEquals(HDF5_SIGNATURE)) {
                return createFallbackResult(file, CheckpointFormat.KERAS_HDF5, "Invalid HDF5 signature (expected \\x89HDF)")
            }

            val superblockVersion = bytes[8].toInt() and 0xFF
            val metadata = linkedMapOf<String, String>(
                "hdf5_superblock_version" to superblockVersion.toString()
            )
            if (superblockVersion in 0..1 && bytes.size > 16) {
                metadata["hdf5_offset_size"] = (bytes[13].toInt() and 0xFF).toString()
                metadata["hdf5_length_size"] = (bytes[14].toInt() and 0xFF).toString()
            } else if (superblockVersion in 2..3 && bytes.size > 12) {
                metadata["hdf5_offset_size"] = (bytes[9].toInt() and 0xFF).toString()
                metadata["hdf5_length_size"] = (bytes[10].toInt() and 0xFF).toString()
            }

            val tensors = mutableListOf<TensorMetadata>()
            // Keras HDF5 files embed JSON `model_config` / layer topology inside metadata objects
            val jsonBlocks = extractEmbeddedJsonObjects(bytes)
            for (jsonStr in jsonBlocks) {
                val obj = runCatching { JsonParser.parseString(jsonStr).asJsonObject }.getOrNull() ?: continue
                if (obj.has("class_name") && obj.has("config")) {
                    val modelClass = obj.get("class_name")?.asString ?: "Model"
                    metadata["keras_class"] = modelClass
                    val config = obj.getAsJsonObject("config")
                    val layers = config?.getAsJsonArray("layers")
                    layers?.forEachIndexed { idx, lEl ->
                        if (!lEl.isJsonObject) return@forEachIndexed
                        val lObj = lEl.asJsonObject
                        val lClass = lObj.get("class_name")?.asString ?: "Layer"
                        val lCfg = lObj.getAsJsonObject("config")
                        val lName = lCfg?.get("name")?.asString ?: "layer_$idx"
                        val units = lCfg?.get("units")?.takeIf { it.isJsonPrimitive }?.asLong
                        val shape = if (units != null) listOf(units) else emptyList()
                        val params = units ?: 0L
                        tensors.add(
                            TensorMetadata(
                                name = "$lName ($lClass)",
                                shape = shape,
                                dtype = lCfg?.get("dtype")?.takeIf { it.isJsonPrimitive }?.asString ?: "float32",
                                parameterCount = params,
                                sizeBytes = params * 4L,
                                layerType = lClass
                            )
                        )
                    }
                    break
                }
            }

            val totalParams = tensors.sumOf { it.parameterCount }
            val summary = if (tensors.isNotEmpty()) {
                generateArchitectureSummary(tensors, totalParams)
            } else {
                "HDF5 v$superblockVersion container verified (${file.length()} bytes); no Keras JSON model_config metadata embedded."
            }

            CheckpointInspectionResult(
                format = CheckpointFormat.KERAS_HDF5,
                fileName = file.name,
                fileSizeBytes = file.length(),
                totalParameters = totalParams,
                tensors = tensors,
                metadata = metadata,
                architectureSummary = summary
            )
        } catch (e: Exception) {
            createFallbackResult(file, CheckpointFormat.KERAS_HDF5, "HDF5 inspection error: ${e.message}")
        }
    }

    private fun extractEmbeddedJsonObjects(bytes: ByteArray): List<String> {
        val text = String(bytes, StandardCharsets.ISO_8859_1)
        val out = mutableListOf<String>()
        var searchFrom = 0
        while (searchFrom < text.length) {
            val start = text.indexOf("{\"class_name\"", searchFrom)
            if (start < 0) break
            var depth = 0
            var inStr = false
            var escaped = false
            var end = -1
            for (i in start until minOf(start + 262_144, text.length)) {
                val c = text[i]
                if (escaped) { escaped = false; continue }
                if (c == '\\') { escaped = true; continue }
                if (c == '"') { inStr = !inStr; continue }
                if (!inStr) {
                    if (c == '{') depth++
                    else if (c == '}') {
                        depth--
                        if (depth == 0) { end = i + 1; break }
                    }
                }
            }
            if (end > start) {
                out.add(text.substring(start, end))
                searchFrom = end
            } else {
                break
            }
        }
        return out
    }

    private fun inspectGeneric(file: File): CheckpointInspectionResult {
        return createFallbackResult(file, CheckpointFormat.GENERIC_BINARY, "Standard binary weights buffer")
    }

    private fun createFallbackResult(file: File, format: CheckpointFormat, message: String): CheckpointInspectionResult {
        return CheckpointInspectionResult(
            format = format,
            fileName = file.name,
            fileSizeBytes = if (file.exists()) file.length() else 0L,
            totalParameters = 0L,
            tensors = emptyList(),
            metadata = mapOf("status" to message),
            architectureSummary = message
        )
    }

    private fun bytesPerDtype(dtype: String): Long = when (dtype.uppercase(Locale.ROOT)) {
        "F64", "FLOAT64", "I64", "INT64", "UINT64", "TORCH.FLOAT64", "TORCH.INT64" -> 8L
        "F32", "FLOAT32", "FLOAT", "I32", "INT32", "UINT32", "TORCH.FLOAT32", "TORCH.INT32" -> 4L
        "F16", "FLOAT16", "BF16", "BFLOAT16", "I16", "INT16", "UINT16", "TORCH.FLOAT16", "TORCH.BFLOAT16" -> 2L
        "I8", "INT8", "U8", "UINT8", "BOOL", "TORCH.INT8", "TORCH.UINT8", "TORCH.BOOL" -> 1L
        else -> 4L
    }

    private fun categorizeLayer(name: String): String {
        val lower = name.lowercase(Locale.ROOT)
        return when {
            lower.contains("embed") || lower.contains("wte") || lower.contains("wpe") -> "Embedding Layer"
            lower.contains("self_attn") || lower.contains("q_proj") || lower.contains("k_proj") ||
                    lower.contains("v_proj") || lower.contains("o_proj") || lower.contains("query") ||
                    lower.contains("key") || lower.contains("value") -> "Self-Attention"
            lower.contains("mlp") || lower.contains("gate_proj") || lower.contains("up_proj") ||
                    lower.contains("down_proj") || lower.contains("fc") -> "MLP Feed-Forward"
            lower.contains("norm") || lower.contains("ln_") -> "Layer Normalization"
            lower.contains("conv") -> "Convolutional"
            lower.contains("head") || lower.contains("classifier") -> "Output / Prediction Head"
            lower.contains("bias") -> "Bias Vector"
            else -> "Linear / Weight Tensor"
        }
    }

    private fun generateArchitectureSummary(tensors: List<TensorMetadata>, totalParams: Long): String {
        if (tensors.isEmpty()) return "No tensor layers registered in checkpoint."

        val formattedParams = when {
            totalParams >= 1_000_000_000L -> String.format(Locale.ROOT, "%.2fB", totalParams / 1_000_000_000.0)
            totalParams >= 1_000_000L -> String.format(Locale.ROOT, "%.2fM", totalParams / 1_000_000.0)
            totalParams >= 1_000L -> String.format(Locale.ROOT, "%.2fK", totalParams / 1_000.0)
            else -> "$totalParams"
        }

        val typeCounts = tensors.groupBy { it.layerType }.mapValues { it.value.size }
        val breakdown = typeCounts.entries.joinToString(", ") { "${it.key}: ${it.value}" }
        return "Model contains $formattedParams parameters across ${tensors.size} weight tensors ($breakdown)."
    }
}
