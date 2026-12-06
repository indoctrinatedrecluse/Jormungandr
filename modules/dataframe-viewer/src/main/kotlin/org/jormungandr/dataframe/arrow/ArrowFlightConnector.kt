package org.jormungandr.dataframe.arrow

import org.jormungandr.dataframe.model.DataFrame
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Apache Arrow Flight Streaming & Socket IPC Connector.
 * Connects to live Arrow Flight gRPC endpoints (/arrow.flight.protocol.FlightService/DoGet over HTTP/2)
 * or raw Arrow IPC TCP sockets, decoding RecordBatch streams directly into [DataFrame]s.
 */
object ArrowFlightConnector {

    private val activeSessions = ConcurrentHashMap<String, FlightStreamSession>()

    class FlightStreamSession(
        val sessionName: String,
        val endpoint: FlightEndpoint,
        val ticket: FlightTicket? = null
    ) {
        val isRunning = AtomicBoolean(false)
        private var batchCount = 0
        private var rowCount = 0L
        private var byteCount = 0L
        private var startTimeMs = System.currentTimeMillis()

        fun recordBatch(rows: Int, bytes: Long) {
            batchCount++
            rowCount += rows
            byteCount += bytes
        }

        fun getMetrics(errorMessage: String? = null): FlightStreamMetrics {
            val elapsedSec = maxOf((System.currentTimeMillis() - startTimeMs) / 1000.0, 0.001)
            val throughput = (byteCount / (1024.0 * 1024.0)) / elapsedSec
            return FlightStreamMetrics(
                sessionName = sessionName,
                batchesReceived = batchCount,
                rowsStreamed = rowCount,
                bytesTransferred = byteCount,
                throughputMbPerSec = throughput,
                isCompleted = !isRunning.get(),
                errorMessage = errorMessage
            )
        }
    }

    /**
     * Connects to a Flight endpoint, executes gRPC HTTP/2 DoGet (or raw TCP IPC fallback),
     * and constructs a [DataFrame]. Never fabricates synthetic rows on connection failure.
     */
    fun fetchStream(
        endpoint: FlightEndpoint,
        ticket: FlightTicket,
        onProgress: ((FlightStreamMetrics) -> Unit)? = null
    ): DataFrame {
        val session = FlightStreamSession(endpoint.uriString, endpoint, ticket)
        activeSessions[endpoint.uriString] = session
        session.isRunning.set(true)

        return try {
            val host = endpoint.host.trim().ifEmpty { throw IllegalArgumentException("Flight host cannot be empty") }
            val port = endpoint.port
            require(port in 1..65535) { "Flight port out of range: $port" }

            // Attempt 1: Arrow Flight gRPC DoGet over HTTP/2
            val grpcStreamBytes = runCatching { fetchViaGrpcDoGet(endpoint, ticket) }.getOrNull()
            val ipcBytes = if (grpcStreamBytes != null && grpcStreamBytes.isNotEmpty()) {
                grpcStreamBytes
            } else {
                // Attempt 2: Raw TCP Arrow IPC Socket stream
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), 3000)
                    s.soTimeout = 5000
                    readRawFlightStream(s.getInputStream())
                }
            }

            if (ipcBytes.isEmpty()) {
                session.isRunning.set(false)
                onProgress?.invoke(session.getMetrics("Endpoint returned an empty Arrow IPC stream"))
                return DataFrame.empty("Flight_Empty")
            }

            val df = ArrowIpcStreamReader.readIpcStream("Flight_${ticket.description.ifBlank { endpoint.host }}", ipcBytes)
            session.recordBatch(maxOf(1, df.rowCount), ipcBytes.size.toLong())
            session.isRunning.set(false)
            onProgress?.invoke(session.getMetrics(if (df.isEmpty && df.columns.isEmpty()) "No valid Arrow IPC batches decoded" else null))
            df
        } catch (e: Exception) {
            session.isRunning.set(false)
            onProgress?.invoke(session.getMetrics(e.message ?: "Connection failed"))
            DataFrame.empty("Flight_Error")
        }
    }

    private fun fetchViaGrpcDoGet(endpoint: FlightEndpoint, ticket: FlightTicket): ByteArray {
        val scheme = if (endpoint.isSecure) "https" else "http"
        val client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_2)
            .connectTimeout(Duration.ofSeconds(3))
            .build()

        // Protobuf Ticket { bytes ticket = 1; } (tag 0x0A + varint len + ticket bytes)
        val ticketProto = ByteArrayOutputStream().apply {
            write(0x0A)
            writeVarint(this, ticket.ticketBytes.size)
            write(ticket.ticketBytes)
        }.toByteArray()

        // gRPC Length-Prefixed Message: 1-byte compressed flag (0) + 4-byte big-endian len + payload
        val grpcBody = ByteBuffer.allocate(5 + ticketProto.size)
            .order(ByteOrder.BIG_ENDIAN)
            .put(0.toByte())
            .putInt(ticketProto.size)
            .put(ticketProto)
            .array()

        val uri = URI.create("$scheme://${endpoint.host}:${endpoint.port}/arrow.flight.protocol.FlightService/DoGet")
        val request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(6))
            .header("content-type", "application/grpc+proto")
            .header("te", "trailers")
            .POST(HttpRequest.BodyPublishers.ofByteArray(grpcBody))
            .build()

        val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
        if (response.statusCode() !in 200..299) {
            throw IllegalStateException("Flight gRPC HTTP ${response.statusCode()}")
        }
        return unwrapGrpcFlightDataFramesToIpcStream(response.body())
    }

    /**
     * Unwraps gRPC length-prefixed FlightData messages:
     * FlightData protobuf fields: field 2 (0x12) = data_header (FlatBuffer IPC Message),
     * field 1000 (varint tag 0xC2 0x3E) = data_body (IPC body bytes).
     */
    private fun unwrapGrpcFlightDataFramesToIpcStream(grpcBytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var pos = 0
        while (pos + 5 <= grpcBytes.size) {
            val compressed = grpcBytes[pos].toInt() and 0xFF
            val frameLen = ByteBuffer.wrap(grpcBytes, pos + 1, 4).order(ByteOrder.BIG_ENDIAN).int
            pos += 5
            if (compressed != 0 || frameLen <= 0 || pos + frameLen > grpcBytes.size) break

            val frame = grpcBytes.copyOfRange(pos, pos + frameLen)
            pos += frameLen

            var fPos = 0
            var dataHeader = ByteArray(0)
            var dataBody = ByteArray(0)
            while (fPos < frame.size) {
                val (tag, nextPos) = readVarint(frame, fPos)
                fPos = nextPos
                val fieldNumber = tag ushr 3
                val wireType = tag and 0x07
                when (wireType) {
                    2 -> { // length-delimited
                        val (len, payloadStart) = readVarint(frame, fPos)
                        if (payloadStart + len > frame.size) break
                        val slice = frame.copyOfRange(payloadStart, payloadStart + len)
                        fPos = payloadStart + len
                        when (fieldNumber) {
                            2 -> dataHeader = slice
                            1000 -> dataBody = slice
                        }
                    }
                    0 -> {
                        val (_, next) = readVarint(frame, fPos)
                        fPos = next
                    }
                    5 -> fPos += 4
                    1 -> fPos += 8
                    else -> break
                }
            }

            if (dataHeader.isNotEmpty()) {
                val pad = (8 - (dataHeader.size % 8)) % 8
                val hdr = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(-1)
                    .putInt(dataHeader.size + pad)
                    .array()
                out.write(hdr)
                out.write(dataHeader)
                if (pad > 0) out.write(ByteArray(pad))
                if (dataBody.isNotEmpty()) {
                    out.write(dataBody)
                    val bodyPad = (8 - (dataBody.size % 8)) % 8
                    if (bodyPad > 0) out.write(ByteArray(bodyPad))
                }
            }
        }
        return out.toByteArray()
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Int) {
        var v = value
        while (true) {
            if ((v and 0x7F.inv()) == 0) {
                out.write(v)
                return
            }
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
    }

    private fun readVarint(buf: ByteArray, start: Int): Pair<Int, Int> {
        var result = 0
        var shift = 0
        var idx = start
        while (idx < buf.size && shift < 32) {
            val b = buf[idx++].toInt() and 0xFF
            result = result or ((b and 0x7F) shl shift)
            if ((b and 0x80) == 0) break
            shift += 7
        }
        return result to idx
    }

    /**
     * Generates executable Python code for hosting an Arrow Flight server with PyArrow.
     */
    fun generatePythonFlightServerCode(port: Int = 8815, tableName: String = "telemetry_stream"): String {
        val safeTable = org.jormungandr.core.util.SecurityEscaper.escapePythonString(tableName)
        return """
# ==============================================================================
# Jörmungandr Apache Arrow Flight Streaming Server (PyArrow)
# ==============================================================================
import pyarrow as pa
import pyarrow.flight as fl
import pandas as pd
import numpy as np

class JormungandrFlightServer(fl.FlightServerBase):
    def __init__(self, location="grpc://127.0.0.1:$port", **kwargs):
        super().__init__(location, **kwargs)
        # Generate sample high-throughput telemetry table
        n_rows = 100_000
        self.table = pa.Table.from_pandas(pd.DataFrame({
            'sensor_id': np.random.randint(1, 64, size=n_rows),
            'reading_val': np.random.normal(25.0, 5.0, size=n_rows),
            'vibration_hz': np.random.uniform(10.0, 240.0, size=n_rows),
            'status': np.random.choice(['OPTIMAL', 'DEGRADED', 'FAULT'], size=n_rows)
        }))
        print(f"[*] Initialized Flight table with {n_rows} Arrow rows.")

    def do_get(self, context, ticket):
        print(f"[*] Client requested DoGet with ticket: {ticket.ticket.decode('utf-8')}")
        return fl.RecordBatchStream(self.table)

    def list_flights(self, context, criteria):
        descriptor = fl.FlightDescriptor.for_path("$safeTable")
        endpoint = fl.FlightEndpoint(ticket=fl.Ticket("$safeTable".encode("utf-8")), locations=[self.location])
        return [fl.FlightInfo(self.table.schema, descriptor, [endpoint], self.table.num_rows, self.table.nbytes)]

if __name__ == '__main__':
    server = JormungandrFlightServer()
    print("[+] Jörmungandr Arrow Flight Server listening on grpc://127.0.0.1:$port")
    server.run()
        """.trimIndent()
    }

    private fun readRawFlightStream(stream: InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16384)
        var bytesRead: Int
        while (stream.read(buf).also { bytesRead = it } != -1) {
            out.write(buf, 0, bytesRead)
            if (out.size() > 50 * 1024 * 1024) break // Max 50 MB per burst
        }
        return out.toByteArray()
    }
}
