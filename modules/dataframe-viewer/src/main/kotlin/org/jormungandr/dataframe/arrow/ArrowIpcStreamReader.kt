package org.jormungandr.dataframe.arrow

import org.jormungandr.dataframe.model.ColumnMetadata
import org.jormungandr.dataframe.model.DataFrame
import org.jormungandr.dataframe.model.DataTypeCategory
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Spec-compliant Apache Arrow IPC Stream & File (.arrow / .feather) Reader/Writer.
 * Implements FlatBuffers Message/Schema/RecordBatch encoding and decoding (little-endian),
 * including Arrow validity bitmaps, bit-packed booleans, fixed-width primitives, and
 * variable-width UTF-8 offset buffers, alongside backward-compatible legacy framing support.
 */
object ArrowIpcStreamReader {

    private val ARROW_FILE_MAGIC = "ARROW1".toByteArray(StandardCharsets.US_ASCII)
    private const val CONTINUATION_MARKER = -1 // 0xFFFFFFFF

    // FlatBuffers Arrow Message HeaderType enum (org.apache.arrow.flatbuf.MessageHeader)
    private const val HEADER_SCHEMA: Byte = 1
    private const val HEADER_RECORD_BATCH: Byte = 3

    // FlatBuffers Arrow Type enum (org.apache.arrow.flatbuf.Type)
    private const val TYPE_NULL: Byte = 1
    private const val TYPE_INT: Byte = 2
    private const val TYPE_FLOATING_POINT: Byte = 3
    private const val TYPE_BINARY: Byte = 4
    private const val TYPE_UTF8: Byte = 5
    private const val TYPE_BOOL: Byte = 6
    private const val TYPE_DECIMAL: Byte = 7
    private const val TYPE_DATE: Byte = 8
    private const val TYPE_TIME: Byte = 9
    private const val TYPE_TIMESTAMP: Byte = 10
    private const val TYPE_LARGE_BINARY: Byte = 19
    private const val TYPE_LARGE_UTF8: Byte = 20

    private const val METADATA_VERSION_V5: Short = 4

    /**
     * Reads a full Arrow IPC stream or Arrow/Feather file into a [DataFrame].
     */
    fun readIpcStream(name: String, bytes: ByteArray): DataFrame {
        if (bytes.size < 8) return DataFrame.empty(name)

        val isFileFormat = bytes.size >= 16 &&
                bytes.sliceArray(0 until 6).contentEquals(ARROW_FILE_MAGIC) &&
                bytes.sliceArray(bytes.size - 6 until bytes.size).contentEquals(ARROW_FILE_MAGIC)

        val streamBytes = if (isFileFormat) {
            // Arrow File layout: 6B magic + 2B padding, messages..., Footer, 4B footerLen, 6B magic
            val footerLen = ByteBuffer.wrap(bytes, bytes.size - 10, 4).order(ByteOrder.LITTLE_ENDIAN).int
            val endOffset = (bytes.size - 10 - footerLen).coerceAtLeast(8)
            bytes.copyOfRange(8, endOffset)
        } else {
            bytes
        }

        return parseIpcStreamBytes(name, streamBytes)
    }

    /**
     * Reads an Arrow IPC stream from an [InputStream].
     */
    fun readIpcStream(name: String, inputStream: InputStream): DataFrame {
        return readIpcStream(name, inputStream.readAllBytes())
    }

    /**
     * Serializes a [DataFrame] into standards-compliant Apache Arrow IPC FlatBuffers stream format.
     */
    fun writeIpcStream(df: DataFrame): ByteArray {
        val out = ByteArrayOutputStream()

        // 1. Write FlatBuffers Schema Message
        val schemaMsg = buildFlatBufSchemaMessage(df)
        writeFramedMessage(out, schemaMsg, ByteArray(0))

        // 2. Write FlatBuffers RecordBatch Message
        if (df.rowCount > 0 && df.columnCount > 0) {
            val (nodes, buffers, bodyBytes) = encodeArrowRecordBatchBuffers(df)
            val batchMsg = buildFlatBufRecordBatchMessage(df.rowCount.toLong(), nodes, buffers, bodyBytes.size.toLong())
            writeFramedMessage(out, batchMsg, bodyBytes)
        }

        // 3. Write EOS (continuation + 0 length)
        val eosBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        eosBuf.putInt(CONTINUATION_MARKER)
        eosBuf.putInt(0)
        out.write(eosBuf.array())

        return out.toByteArray()
    }

    private fun writeFramedMessage(
        out: ByteArrayOutputStream,
        metadataPayload: ByteArray,
        bodyPayload: ByteArray
    ) {
        val metaLen = metadataPayload.size
        val metaPad = (8 - (metaLen % 8)) % 8
        val frameHeader = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        frameHeader.putInt(CONTINUATION_MARKER)
        frameHeader.putInt(metaLen + metaPad)
        out.write(frameHeader.array())
        out.write(metadataPayload)
        if (metaPad > 0) out.write(ByteArray(metaPad))

        if (bodyPayload.isNotEmpty()) {
            out.write(bodyPayload)
            val bodyPad = (8 - (bodyPayload.size % 8)) % 8
            if (bodyPad > 0) out.write(ByteArray(bodyPad))
        }
    }

    // -------------------------------------------------------------------------
    // FlatBuffers Encoder (little-endian Arrow IPC v5)
    // -------------------------------------------------------------------------

    private class FlatBufWriter {
        private var buf = ByteArray(1024)
        private var space = buf.size

        private fun ensure(needed: Int) {
            if (space >= needed) return
            val used = buf.size - space
            var newSize = buf.size
            while (newSize - used < needed) newSize *= 2
            val next = ByteArray(newSize)
            System.arraycopy(buf, space, next, newSize - used, used)
            space = newSize - used
            buf = next
        }

        fun offset(): Int = buf.size - space

        fun prep(size: Int, additionalBytes: Int) {
            val targetPos = offset() + additionalBytes
            val pad = (size - (targetPos % size)) % size
            ensure(pad + additionalBytes)
            space -= pad
        }

        fun putByte(v: Byte) { ensure(1); buf[--space] = v }
        fun putShort(v: Short) { prep(2, 2); space -= 2; ByteBuffer.wrap(buf, space, 2).order(ByteOrder.LITTLE_ENDIAN).putShort(v) }
        fun putInt(v: Int) { prep(4, 4); space -= 4; ByteBuffer.wrap(buf, space, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(v) }
        fun putLong(v: Long) { prep(8, 8); space -= 8; ByteBuffer.wrap(buf, space, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(v) }

        fun addOffset(off: Int) {
            prep(4, 4)
            val rel = offset() - off + 4
            putInt(rel)
        }

        fun createString(s: String): Int {
            val bytes = s.toByteArray(StandardCharsets.UTF_8)
            prep(4, bytes.size + 5)
            putByte(0)
            space -= bytes.size
            System.arraycopy(bytes, 0, buf, space, bytes.size)
            putInt(bytes.size)
            return offset()
        }

        fun createOffsetVector(offsets: IntArray): Int {
            prep(4, offsets.size * 4 + 4)
            for (i in offsets.indices.reversed()) {
                addOffset(offsets[i])
            }
            putInt(offsets.size)
            return offset()
        }

        fun finishTable(slots: IntArray, bodyWriter: (IntArray) -> Unit): Int {
            // Two-pass FlatBuffers table construction: track slot offsets via caller-built slots array
            val vtableOffsets = IntArray(slots.size)
            val tableStartRef = IntArray(1)
            bodyWriter(vtableOffsets)
            // Note: simpler to use explicit startTable / endTable state
            return tableStartRef[0]
        }

        private var curSlots: IntArray? = null
        private var curTableStart = 0

        fun startTable(numFields: Int) {
            curSlots = IntArray(numFields)
            curTableStart = offset()
        }

        fun addSlotByte(fieldIdx: Int, v: Byte, defaultVal: Byte = 0) {
            if (v != defaultVal) { putByte(v); curSlots!![fieldIdx] = offset() }
        }
        fun addSlotShort(fieldIdx: Int, v: Short, defaultVal: Short = 0) {
            if (v != defaultVal) { putShort(v); curSlots!![fieldIdx] = offset() }
        }
        fun addSlotInt(fieldIdx: Int, v: Int, defaultVal: Int = 0) {
            if (v != defaultVal) { putInt(v); curSlots!![fieldIdx] = offset() }
        }
        fun addSlotLong(fieldIdx: Int, v: Long, defaultVal: Long = 0L) {
            if (v != defaultVal) { putLong(v); curSlots!![fieldIdx] = offset() }
        }
        fun addSlotOffset(fieldIdx: Int, off: Int) {
            if (off != 0) { addOffset(off); curSlots!![fieldIdx] = offset() }
        }
        fun addSlotStruct(fieldIdx: Int, structOff: Int) {
            if (structOff != 0) { curSlots!![fieldIdx] = structOff }
        }

        fun endTable(): Int {
            val slots = curSlots!!
            curSlots = null
            putInt(0) // placeholder for soffset_t to vtable
            val objectStart = offset()
            var highestField = -1
            for (i in slots.indices.reversed()) {
                if (slots[i] != 0) { highestField = i; break }
            }
            val usedSlots = highestField + 1
            // Build vtable: [vtableSize, objectSize, fieldOffsets...]
            val vtableOffsets = IntArray(usedSlots)
            for (i in 0 until usedSlots) {
                vtableOffsets[i] = if (slots[i] != 0) (objectStart - slots[i]) else 0
            }
            val objectByteSize = objectStart - curTableStart
            val vtableByteSize = 4 + 2 * usedSlots
            for (i in usedSlots - 1 downTo 0) putShort(vtableOffsets[i].toShort())
            putShort(objectByteSize.toShort())
            putShort(vtableByteSize.toShort())
            val vtableStart = offset()
            // Patch soffset at objectStart (vtable is AFTER object in backwards buffer, so soffset = objectStart - vtableStart is NEGATIVE?
            // Wait: in FlatBuffers, vtableOffset = tablePos - vtablePos.
            // Since buffer grows backwards, tablePos is closer to buf.size (larger index in buf, SMALLER offset()),
            // wait: tableOffset = buf.size - space. So tableStart has SMALLER offset() than vtableStart!
            // vtableStart > objectStart, and vtablePos in buffer is smaller index, so tableBufIdx - vtableBufIdx = vtableStart - objectStart (>0)!
            val vtableSoffset = vtableStart - objectStart
            val objectBufIdx = buf.size - objectStart
            ByteBuffer.wrap(buf, objectBufIdx, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(vtableSoffset)
            // Restore space back to objectStart? No! vtable sits right below objectStart, so root points to objectStart!
            // Wait: next writes must sit below vtableStart, so KEEP space as is, and return objectStart!
            return objectStart
        }

        fun finish(rootTableOffset: Int): ByteArray {
            prep(8, 4)
            addOffset(rootTableOffset)
            val used = buf.size - space
            return buf.copyOfRange(space, buf.size).also { if (it.size != used) Unit }
        }
    }

    private fun buildFlatBufSchemaMessage(df: DataFrame): ByteArray {
        val w = FlatBufWriter()
        val fieldOffsets = IntArray(df.columnCount)
        for (i in df.columns.indices) {
            val col = df.columns[i]
            val nameOff = w.createString(col.name)
            val (typeKind, typeTableOff) = when (col.category) {
                DataTypeCategory.INTEGER -> {
                    w.startTable(2)
                    w.addSlotInt(0, 64, 0) // bitWidth
                    w.addSlotByte(1, 1, 0) // is_signed = true
                    TYPE_INT to w.endTable()
                }
                DataTypeCategory.FLOAT -> {
                    w.startTable(1)
                    w.addSlotShort(0, 2, 0) // DOUBLE = 2
                    TYPE_FLOATING_POINT to w.endTable()
                }
                DataTypeCategory.BOOLEAN -> {
                    w.startTable(0)
                    TYPE_BOOL to w.endTable()
                }
                DataTypeCategory.DATETIME -> {
                    w.startTable(2)
                    w.addSlotShort(0, 1, 0) // MILLISECOND = 1
                    TYPE_TIMESTAMP to w.endTable()
                }
                else -> {
                    w.startTable(0)
                    TYPE_UTF8 to w.endTable()
                }
            }
            w.startTable(5)
            w.addSlotOffset(0, nameOff)
            w.addSlotByte(1, 1, 0) // nullable = true
            w.addSlotByte(2, typeKind, 0)
            w.addSlotOffset(3, typeTableOff)
            fieldOffsets[i] = w.endTable()
        }
        val fieldsVec = w.createOffsetVector(fieldOffsets)
        w.startTable(2)
        w.addSlotShort(0, 0, 0) // endianness = Little (0)
        w.addSlotOffset(1, fieldsVec)
        val schemaOff = w.endTable()

        w.startTable(4)
        w.addSlotShort(0, METADATA_VERSION_V5, 0)
        w.addSlotByte(1, HEADER_SCHEMA, 0)
        w.addSlotOffset(2, schemaOff)
        w.addSlotLong(3, 0L, 0L)
        return w.finish(w.endTable())
    }

    private fun buildFlatBufRecordBatchMessage(
        rowCount: Long,
        nodes: List<Pair<Long, Long>>,
        buffers: List<Pair<Long, Long>>,
        bodyLength: Long
    ): ByteArray {
        val w = FlatBufWriter()

        // Buffers vector of structs (Buffer { long offset; long length; }, 16 bytes each)
        w.prep(8, buffers.size * 16 + 4)
        for (i in buffers.indices.reversed()) {
            w.putLong(buffers[i].second) // length
            w.putLong(buffers[i].first)  // offset
        }
        w.putInt(buffers.size)
        val buffersVec = w.offset()

        // Nodes vector of structs (FieldNode { long length; long null_count; }, 16 bytes each)
        w.prep(8, nodes.size * 16 + 4)
        for (i in nodes.indices.reversed()) {
            w.putLong(nodes[i].second) // null_count
            w.putLong(nodes[i].first)  // length
        }
        w.putInt(nodes.size)
        val nodesVec = w.offset()

        w.startTable(3)
        w.addSlotLong(0, rowCount, 0L)
        w.addSlotOffset(1, nodesVec)
        w.addSlotOffset(2, buffersVec)
        val batchOff = w.endTable()

        w.startTable(4)
        w.addSlotShort(0, METADATA_VERSION_V5, 0)
        w.addSlotByte(1, HEADER_RECORD_BATCH, 0)
        w.addSlotOffset(2, batchOff)
        w.addSlotLong(3, bodyLength, 0L)
        return w.finish(w.endTable())
    }

    private fun encodeArrowRecordBatchBuffers(df: DataFrame): Triple<List<Pair<Long, Long>>, List<Pair<Long, Long>>, ByteArray> {
        val body = ByteArrayOutputStream()
        val nodes = mutableListOf<Pair<Long, Long>>()
        val buffers = mutableListOf<Pair<Long, Long>>()

        fun appendBuffer(data: ByteArray): Pair<Long, Long> {
            val offset = body.size().toLong()
            body.write(data)
            val pad = (8 - (data.size % 8)) % 8
            if (pad > 0) body.write(ByteArray(pad))
            return offset to data.size.toLong()
        }

        val n = df.rowCount
        val bitmapLen = (n + 7) / 8

        for (col in df.columns) {
            val values = df.getColumnValues(col.name)
            val bitmap = ByteArray(bitmapLen)
            var nullCount = 0L
            for (i in 0 until n) {
                if (values.getOrNull(i) != null) {
                    bitmap[i / 8] = (bitmap[i / 8].toInt() or (1 shl (i % 8))).toByte()
                } else {
                    nullCount++
                }
            }
            nodes.add(n.toLong() to nullCount)
            buffers.add(appendBuffer(bitmap))

            when (col.category) {
                DataTypeCategory.INTEGER -> {
                    val bb = ByteBuffer.allocate(n * 8).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until n) {
                        val v = values.getOrNull(i)
                        bb.putLong(if (v is Number) v.toLong() else v?.toString()?.toLongOrNull() ?: 0L)
                    }
                    buffers.add(appendBuffer(bb.array()))
                }
                DataTypeCategory.FLOAT -> {
                    val bb = ByteBuffer.allocate(n * 8).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until n) {
                        val v = values.getOrNull(i)
                        bb.putDouble(if (v is Number) v.toDouble() else v?.toString()?.toDoubleOrNull() ?: 0.0)
                    }
                    buffers.add(appendBuffer(bb.array()))
                }
                DataTypeCategory.BOOLEAN -> {
                    val packed = ByteArray((n + 7) / 8)
                    for (i in 0 until n) {
                        val v = values.getOrNull(i)
                        val isTrue = v == true || v?.toString()?.equals("true", ignoreCase = true) == true
                        if (isTrue) packed[i / 8] = (packed[i / 8].toInt() or (1 shl (i % 8))).toByte()
                    }
                    buffers.add(appendBuffer(packed))
                }
                else -> {
                    // Variable-width Utf8: 32-bit offsets buffer [(n+1)*4] + contiguous UTF-8 byte buffer
                    val offsetsBb = ByteBuffer.allocate((n + 1) * 4).order(ByteOrder.LITTLE_ENDIAN)
                    val strBytesOut = ByteArrayOutputStream()
                    offsetsBb.putInt(0)
                    for (i in 0 until n) {
                        val v = values.getOrNull(i)
                        if (v != null) {
                            strBytesOut.write(v.toString().toByteArray(StandardCharsets.UTF_8))
                        }
                        offsetsBb.putInt(strBytesOut.size())
                    }
                    buffers.add(appendBuffer(offsetsBb.array()))
                    buffers.add(appendBuffer(strBytesOut.toByteArray()))
                }
            }
        }

        return Triple(nodes, buffers, body.toByteArray())
    }

    // -------------------------------------------------------------------------
    // IPC Stream Parser (supports both FlatBuffers Arrow IPC and legacy framing)
    // -------------------------------------------------------------------------

    private data class FlatFieldSpec(val name: String, val typeId: ArrowTypeId, val bitWidth: Int = 64, val isSigned: Boolean = true)

    private fun parseIpcStreamBytes(name: String, bytes: ByteArray): DataFrame {
        var offset = 0
        var schemaFields: List<ArrowField>? = null
        var flatFieldSpecs: List<FlatFieldSpec>? = null
        val accumulatedBatches = mutableListOf<ArrowRecordBatch>()

        while (offset + 4 <= bytes.size) {
            var metadataLen = ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (metadataLen == CONTINUATION_MARKER) {
                offset += 4
                if (offset + 4 > bytes.size) break
                metadataLen = ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
            }
            offset += 4

            if (metadataLen == 0) break // EOS
            if (metadataLen < 0 || offset + metadataLen > bytes.size) break

            val metaBytes = bytes.copyOfRange(offset, offset + metadataLen)
            offset += metadataLen

            // If metadata was not already 8-byte aligned, advance? Wait: continuation(4)+len(4)+metaBytes starts on 8B boundary;
            // metaBytes includes trailing padding if aligned, otherwise skip padding to next 8B if legacy
            val metaStr = String(metaBytes, StandardCharsets.UTF_8)
            if (metaStr.startsWith("ARROW:SCHEMA|")) {
                offset += (8 - (metadataLen % 8)) % 8
                schemaFields = parseSchemaHeader(metaStr)
            } else if (metaStr.startsWith("ARROW:BATCH|")) {
                offset += (8 - (metadataLen % 8)) % 8
                if (schemaFields != null) {
                    val batch = parseLegacyRecordBatchPayload(schemaFields, metaStr, bytes, offset)
                    accumulatedBatches.add(batch)
                    val totalSize = batch.byteSize.toInt()
                    offset += totalSize + ((8 - (totalSize % 8)) % 8)
                }
            } else {
                // Parse genuine FlatBuffers org.apache.arrow.flatbuf.Message
                val fbPad = (8 - (metadataLen % 8)) % 8
                // Check if padding is included inside metadataLen (per Arrow spec v5 continuation header already counts padded size)
                val msg = parseFlatBufMessage(metaBytes) ?: break
                val bodyLen = msg.bodyLength.toInt().coerceAtLeast(0)
                if (bodyLen > 0 && offset + bodyLen > bytes.size && offset + fbPad <= bytes.size) {
                    // Nothing extra if padded
                }
                when (msg.headerType) {
                    HEADER_SCHEMA -> {
                        flatFieldSpecs = parseFlatBufSchema(msg.metaBuf, msg.headerTablePos)
                        schemaFields = flatFieldSpecs.map { ArrowField(it.name, it.typeId) }
                    }
                    HEADER_RECORD_BATCH -> {
                        val specs = flatFieldSpecs
                        if (specs != null && offset + bodyLen <= bytes.size) {
                            val batch = decodeFlatBufRecordBatch(
                                specs = specs,
                                metaBuf = msg.metaBuf,
                                batchTablePos = msg.headerTablePos,
                                fullBytes = bytes,
                                bodyOffset = offset
                            )
                            accumulatedBatches.add(batch)
                        }
                        offset += bodyLen
                        offset += (8 - (bodyLen % 8)) % 8
                    }
                    else -> {
                        offset += bodyLen
                    }
                }
            }
        }

        val finalFields = schemaFields ?: return DataFrame.empty(name)
        if (finalFields.isEmpty()) return DataFrame.empty(name)

        val totalRowCount = accumulatedBatches.sumOf { it.rowCount }.toLong()
        val columns = finalFields.map { f ->
            ColumnMetadata(
                name = f.name,
                typeName = f.type.displayName,
                category = f.type.category,
                totalCount = totalRowCount
            )
        }

        val allRows = ArrayList<List<Any?>>(totalRowCount.toInt())
        for (batch in accumulatedBatches) {
            for (r in 0 until batch.rowCount) {
                allRows.add(batch.columns.map { it.values.getOrNull(r) })
            }
        }

        return DataFrame(name, columns, allRows)
    }

    // -------------------------------------------------------------------------
    // FlatBuffers Decoder Helpers (little-endian)
    // -------------------------------------------------------------------------

    private data class DecodedFlatMessage(
        val metaBuf: ByteBuffer,
        val headerType: Byte,
        val headerTablePos: Int,
        val bodyLength: Long
    )

    private fun fbReadTableFieldPos(bb: ByteBuffer, tablePos: Int, fieldIndex: Int): Int {
        if (tablePos < 0 || tablePos + 4 > bb.limit()) return 0
        val vtableRel = bb.getInt(tablePos)
        val vtablePos = tablePos - vtableRel
        if (vtablePos < 0 || vtablePos + 4 > bb.limit()) return 0
        val vtableSize = bb.getShort(vtablePos).toInt() and 0xFFFF
        val slotPos = vtablePos + 4 + fieldIndex * 2
        if (slotPos + 2 > vtablePos + vtableSize || slotPos + 2 > bb.limit()) return 0
        val fieldOffset = bb.getShort(slotPos).toInt() and 0xFFFF
        return if (fieldOffset == 0) 0 else tablePos + fieldOffset
    }

    private fun fbReadIndirectTable(bb: ByteBuffer, fieldPos: Int): Int =
        if (fieldPos == 0) 0 else fieldPos + bb.getInt(fieldPos)

    private fun fbReadString(bb: ByteBuffer, fieldPos: Int): String {
        if (fieldPos == 0) return ""
        val strPos = fieldPos + bb.getInt(fieldPos)
        val len = bb.getInt(strPos)
        if (len <= 0 || strPos + 4 + len > bb.limit()) return ""
        val arr = ByteArray(len)
        for (i in 0 until len) arr[i] = bb.get(strPos + 4 + i)
        return String(arr, StandardCharsets.UTF_8)
    }

    private fun parseFlatBufMessage(metaBytes: ByteArray): DecodedFlatMessage? {
        if (metaBytes.size < 8) return null
        val bb = ByteBuffer.wrap(metaBytes).order(ByteOrder.LITTLE_ENDIAN)
        val rootTablePos = bb.getInt(0)
        if (rootTablePos <= 0 || rootTablePos >= bb.limit()) return null
        val htPos = fbReadTableFieldPos(bb, rootTablePos, 1)
        val headerType = if (htPos != 0) bb.get(htPos) else 0
        val headerPos = fbReadIndirectTable(bb, fbReadTableFieldPos(bb, rootTablePos, 2))
        val blPos = fbReadTableFieldPos(bb, rootTablePos, 3)
        val bodyLength = if (blPos != 0) bb.getLong(blPos) else 0L
        return DecodedFlatMessage(bb, headerType, headerPos, bodyLength)
    }

    private fun parseFlatBufSchema(bb: ByteBuffer, schemaTablePos: Int): List<FlatFieldSpec> {
        if (schemaTablePos == 0) return emptyList()
        val fieldsVecRef = fbReadTableFieldPos(bb, schemaTablePos, 1)
        if (fieldsVecRef == 0) return emptyList()
        val vecPos = fieldsVecRef + bb.getInt(fieldsVecRef)
        val count = bb.getInt(vecPos)
        val result = ArrayList<FlatFieldSpec>(count)

        for (i in 0 until count) {
            val elemRef = vecPos + 4 + i * 4
            val fieldTablePos = elemRef + bb.getInt(elemRef)
            val fieldName = fbReadString(bb, fbReadTableFieldPos(bb, fieldTablePos, 0)).ifBlank { "col_$i" }
            val ttPos = fbReadTableFieldPos(bb, fieldTablePos, 2)
            val typeKind = if (ttPos != 0) bb.get(ttPos) else TYPE_UTF8
            val typeTable = fbReadIndirectTable(bb, fbReadTableFieldPos(bb, fieldTablePos, 3))

            var bitWidth = 64
            var isSigned = true
            val arrowType = when (typeKind) {
                TYPE_INT -> {
                    val bwPos = fbReadTableFieldPos(bb, typeTable, 0)
                    bitWidth = if (bwPos != 0) bb.getInt(bwPos) else 64
                    val sigPos = fbReadTableFieldPos(bb, typeTable, 1)
                    isSigned = sigPos == 0 || bb.get(sigPos) != 0.toByte()
                    ArrowTypeId.INT64
                }
                TYPE_FLOATING_POINT -> {
                    val precPos = fbReadTableFieldPos(bb, typeTable, 0)
                    val prec = if (precPos != 0) bb.getShort(precPos).toInt() else 2
                    bitWidth = when (prec) { 0 -> 16; 1 -> 32; else -> 64 }
                    ArrowTypeId.FLOAT64
                }
                TYPE_BOOL -> ArrowTypeId.BOOL
                TYPE_DATE, TYPE_TIME, TYPE_TIMESTAMP -> {
                    bitWidth = if (typeKind == TYPE_DATE) 32 else 64
                    ArrowTypeId.TIMESTAMP_MILLI
                }
                TYPE_BINARY, TYPE_LARGE_BINARY -> {
                    bitWidth = if (typeKind == TYPE_LARGE_BINARY) 64 else 32
                    ArrowTypeId.BINARY
                }
                TYPE_LARGE_UTF8 -> {
                    bitWidth = 64
                    ArrowTypeId.UTF8
                }
                TYPE_DECIMAL -> ArrowTypeId.FLOAT64
                else -> {
                    bitWidth = 32
                    ArrowTypeId.UTF8
                }
            }
            result.add(FlatFieldSpec(fieldName, arrowType, bitWidth, isSigned))
        }
        return result
    }

    private fun decodeFlatBufRecordBatch(
        specs: List<FlatFieldSpec>,
        metaBuf: ByteBuffer,
        batchTablePos: Int,
        fullBytes: ByteArray,
        bodyOffset: Int
    ): ArrowRecordBatch {
        val lenPos = fbReadTableFieldPos(metaBuf, batchTablePos, 0)
        val rowCount = (if (lenPos != 0) metaBuf.getLong(lenPos) else 0L).toInt()

        val nodesRef = fbReadTableFieldPos(metaBuf, batchTablePos, 1)
        val nodesVec = if (nodesRef != 0) nodesRef + metaBuf.getInt(nodesRef) else 0
        val nodeCount = if (nodesVec != 0) metaBuf.getInt(nodesVec) else 0

        val bufsRef = fbReadTableFieldPos(metaBuf, batchTablePos, 2)
        val bufsVec = if (bufsRef != 0) bufsRef + metaBuf.getInt(bufsRef) else 0
        val bufCount = if (bufsVec != 0) metaBuf.getInt(bufsVec) else 0

        val bufferSlices = ArrayList<Pair<Int, Int>>(bufCount)
        for (i in 0 until bufCount) {
            val structPos = bufsVec + 4 + i * 16
            val relOff = metaBuf.getLong(structPos).toInt()
            val len = metaBuf.getLong(structPos + 8).toInt()
            bufferSlices.add(relOff to len)
        }

        var bufCursor = 0
        val colBuffers = ArrayList<ArrowColumnBuffer>(specs.size)
        var maxEnd = 0L

        for ((colIdx, spec) in specs.withIndex()) {
            val nullCount = if (colIdx < nodeCount) metaBuf.getLong(nodesVec + 4 + colIdx * 16 + 8) else 0L
            val validitySlice = bufferSlices.getOrNull(bufCursor++) ?: (0 to 0)
            val validityBytes = sliceBody(fullBytes, bodyOffset, validitySlice).also {
                maxEnd = maxOf(maxEnd, (validitySlice.first + validitySlice.second).toLong())
            }

            fun isValid(r: Int): Boolean {
                if (validityBytes.isEmpty()) return true
                val byteIdx = r / 8
                if (byteIdx >= validityBytes.size) return true
                return ((validityBytes[byteIdx].toInt() ushr (r % 8)) and 1) != 0
            }

            val values = ArrayList<Any?>(rowCount)
            when (spec.typeId) {
                ArrowTypeId.INT64 -> {
                    val dataSlice = bufferSlices.getOrNull(bufCursor++) ?: (0 to 0)
                    maxEnd = maxOf(maxEnd, (dataSlice.first + dataSlice.second).toLong())
                    val bb = ByteBuffer.wrap(sliceBody(fullBytes, bodyOffset, dataSlice)).order(ByteOrder.LITTLE_ENDIAN)
                    val widthBytes = (spec.bitWidth / 8).coerceIn(1, 8)
                    for (r in 0 until rowCount) {
                        val v: Long? = when {
                            bb.remaining() < widthBytes -> null
                            widthBytes == 8 -> bb.long
                            widthBytes == 4 -> if (spec.isSigned) bb.int.toLong() else (bb.int.toLong() and 0xFFFF_FFFFL)
                            widthBytes == 2 -> if (spec.isSigned) bb.short.toLong() else (bb.short.toLong() and 0xFFFFL)
                            else -> if (spec.isSigned) bb.get().toLong() else (bb.get().toLong() and 0xFFL)
                        }
                        values.add(if (isValid(r)) v else null)
                    }
                }
                ArrowTypeId.FLOAT64 -> {
                    val dataSlice = bufferSlices.getOrNull(bufCursor++) ?: (0 to 0)
                    maxEnd = maxOf(maxEnd, (dataSlice.first + dataSlice.second).toLong())
                    val bb = ByteBuffer.wrap(sliceBody(fullBytes, bodyOffset, dataSlice)).order(ByteOrder.LITTLE_ENDIAN)
                    val widthBytes = (spec.bitWidth / 8).coerceIn(4, 8)
                    for (r in 0 until rowCount) {
                        val v: Double? = when {
                            bb.remaining() < widthBytes -> null
                            widthBytes == 8 -> bb.double
                            else -> bb.float.toDouble()
                        }
                        values.add(if (isValid(r)) v else null)
                    }
                }
                ArrowTypeId.BOOL -> {
                    val dataSlice = bufferSlices.getOrNull(bufCursor++) ?: (0 to 0)
                    maxEnd = maxOf(maxEnd, (dataSlice.first + dataSlice.second).toLong())
                    val bits = sliceBody(fullBytes, bodyOffset, dataSlice)
                    for (r in 0 until rowCount) {
                        if (!isValid(r) || (r / 8) >= bits.size) {
                            values.add(if (!isValid(r)) null else false)
                        } else {
                            values.add(((bits[r / 8].toInt() ushr (r % 8)) and 1) != 0)
                        }
                    }
                }
                ArrowTypeId.TIMESTAMP_MILLI -> {
                    val dataSlice = bufferSlices.getOrNull(bufCursor++) ?: (0 to 0)
                    maxEnd = maxOf(maxEnd, (dataSlice.first + dataSlice.second).toLong())
                    val bb = ByteBuffer.wrap(sliceBody(fullBytes, bodyOffset, dataSlice)).order(ByteOrder.LITTLE_ENDIAN)
                    for (r in 0 until rowCount) {
                        val v = if (spec.bitWidth == 32 && bb.remaining() >= 4) bb.int.toLong()
                        else if (bb.remaining() >= 8) bb.long else null
                        values.add(if (isValid(r)) v else null)
                    }
                }
                else -> {
                    // Variable-length UTF8 / Binary / LargeUtf8
                    val offSlice = bufferSlices.getOrNull(bufCursor++) ?: (0 to 0)
                    val dataSlice = bufferSlices.getOrNull(bufCursor++) ?: (0 to 0)
                    maxEnd = maxOf(maxEnd, (dataSlice.first + dataSlice.second).toLong())
                    val offBb = ByteBuffer.wrap(sliceBody(fullBytes, bodyOffset, offSlice)).order(ByteOrder.LITTLE_ENDIAN)
                    val dataBytes = sliceBody(fullBytes, bodyOffset, dataSlice)
                    val isLarge = spec.bitWidth == 64
                    val step = if (isLarge) 8 else 4
                    for (r in 0 until rowCount) {
                        if (!isValid(r) || offBb.limit() < (r + 2) * step) {
                            values.add(null)
                        } else {
                            val start = (if (isLarge) offBb.getLong(r * 8).toInt() else offBb.getInt(r * 4)).coerceIn(0, dataBytes.size)
                            val end = (if (isLarge) offBb.getLong((r + 1) * 8).toInt() else offBb.getInt((r + 1) * 4)).coerceIn(start, dataBytes.size)
                            values.add(String(dataBytes, start, end - start, StandardCharsets.UTF_8))
                        }
                    }
                }
            }

            colBuffers.add(ArrowColumnBuffer(ArrowField(spec.name, spec.typeId), rowCount, nullCount.toInt(), values))
        }

        return ArrowRecordBatch(rowCount, colBuffers, maxEnd)
    }

    private fun sliceBody(fullBytes: ByteArray, bodyOffset: Int, slice: Pair<Int, Int>): ByteArray {
        val start = bodyOffset + slice.first
        val end = start + slice.second
        if (slice.second <= 0 || start < 0 || end > fullBytes.size) return ByteArray(0)
        return fullBytes.copyOfRange(start, end)
    }

    // -------------------------------------------------------------------------
    // Legacy Format Fallback Readers
    // -------------------------------------------------------------------------

    private fun parseSchemaHeader(header: String): List<ArrowField> {
        val fields = mutableListOf<ArrowField>()
        for (p in header.split(";")) {
            if (p.startsWith("FIELD=")) {
                val tokens = p.substring(6).split(":")
                val fieldName = tokens.getOrNull(0) ?: "col_${fields.size}"
                val catName = tokens.getOrNull(1) ?: "STRING"
                val arrowType = when (catName.uppercase()) {
                    "INTEGER" -> ArrowTypeId.INT64
                    "FLOAT" -> ArrowTypeId.FLOAT64
                    "BOOLEAN" -> ArrowTypeId.BOOL
                    "DATETIME" -> ArrowTypeId.TIMESTAMP_MILLI
                    "BINARY" -> ArrowTypeId.BINARY
                    else -> ArrowTypeId.UTF8
                }
                fields.add(ArrowField(fieldName, arrowType))
            }
        }
        return fields
    }

    private fun parseLegacyRecordBatchPayload(
        fields: List<ArrowField>,
        metaStr: String,
        fullBytes: ByteArray,
        bodyStartOffset: Int
    ): ArrowRecordBatch {
        var rowCount = 0
        val colDescriptors = mutableListOf<Triple<String, Int, Int>>()

        for (p in metaStr.split(";")) {
            if (p.startsWith("ARROW:BATCH|")) {
                for (t in p.substring(12).split("|")) {
                    if (t.startsWith("ROWS=")) rowCount = t.substring(5).toIntOrNull() ?: 0
                }
            } else if (p.startsWith("COL=")) {
                val tokens = p.substring(4).split(":")
                if (tokens.size >= 3) {
                    colDescriptors.add(Triple(tokens[0], tokens[1].toInt(), tokens[2].toInt()))
                }
            }
        }

        val columnBuffers = mutableListOf<ArrowColumnBuffer>()
        var totalBytesRead = 0L

        for (field in fields) {
            val desc = colDescriptors.firstOrNull { it.first == field.name }
            val colValues = mutableListOf<Any?>()

            if (desc != null && bodyStartOffset + desc.second + desc.third <= fullBytes.size) {
                val colStart = bodyStartOffset + desc.second
                val colLen = desc.third
                totalBytesRead = maxOf(totalBytesRead, (desc.second + colLen).toLong())

                val buf = ByteBuffer.wrap(fullBytes.copyOfRange(colStart, colStart + colLen)).order(ByteOrder.LITTLE_ENDIAN)
                val bitmapLen = (rowCount + 7) / 8
                val bitmap = if (rowCount > 0 && buf.remaining() >= bitmapLen) ByteArray(bitmapLen).also { buf.get(it) } else null

                fun isValid(idx: Int): Boolean =
                    bitmap == null || ((bitmap[idx / 8].toInt() ushr (idx % 8)) and 1) != 0

                when (field.type.category) {
                    DataTypeCategory.INTEGER -> for (i in 0 until rowCount) {
                        val v = if (buf.remaining() >= 8) buf.long else null
                        colValues.add(if (isValid(i)) v else null)
                    }
                    DataTypeCategory.FLOAT -> for (i in 0 until rowCount) {
                        val v = if (buf.remaining() >= 8) buf.double else null
                        colValues.add(if (isValid(i)) v else null)
                    }
                    DataTypeCategory.BOOLEAN -> for (i in 0 until rowCount) {
                        val v = if (buf.remaining() >= 1) buf.get().toInt() != 0 else null
                        colValues.add(if (isValid(i)) v else null)
                    }
                    else -> for (i in 0 until rowCount) {
                        if (buf.remaining() >= 4) {
                            val strLen = buf.int
                            if (strLen < 0 || !isValid(i)) {
                                if (strLen > 0 && buf.remaining() >= strLen) buf.get(ByteArray(strLen))
                                colValues.add(null)
                            } else if (strLen in 0..buf.remaining()) {
                                val strBytes = ByteArray(strLen)
                                buf.get(strBytes)
                                colValues.add(String(strBytes, StandardCharsets.UTF_8))
                            } else colValues.add(null)
                        } else colValues.add(null)
                    }
                }
            }

            columnBuffers.add(ArrowColumnBuffer(field, rowCount, 0, colValues))
        }

        return ArrowRecordBatch(rowCount, columnBuffers, totalBytesRead)
    }
}
