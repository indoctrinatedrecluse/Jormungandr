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

package org.jormungandr.jupyter.remote

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jormungandr.jupyter.kernel.ExecutionResult
import org.jormungandr.jupyter.kernel.KernelSession
import org.jormungandr.jupyter.kernel.KernelStatus
import org.jormungandr.jupyter.model.CellOutput
import org.jormungandr.jupyter.model.JupyterKernelSpec
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletionStage

/**
 * Configuration for connecting to a remote Jupyter Server or Gateway.
 */
data class RemoteGatewayConfig(
    val name: String = "Remote GPU Cluster",
    val baseUrl: String = "http://localhost:8888",
    val token: String? = null,
    val useSshTunnel: Boolean = false,
    val sshHost: String = "remote-gpu.internal",
    val sshPort: Int = 22,
    val sshUser: String = "ubuntu",
    val sshKeyPath: String? = null,
    val localForwardPort: Int = 8888,
    val remotePort: Int = 8888
)

/**
 * Information describing a running kernel on a remote Jupyter server.
 */
data class RemoteKernelInfo(
    val id: String,
    val name: String,
    val executionState: String,
    val connections: Int,
    val lastActivity: String
)

/**
 * Information describing an available remote kernel specification.
 */
data class RemoteKernelSpecInfo(
    val name: String,
    val displayName: String,
    val language: String,
    val argv: List<String> = emptyList()
)

/**
 * Client for managing connections and remote execution against Jupyter Server / JupyterHub / Gateway.
 */
class RemoteJupyterGatewayClient(
    val config: RemoteGatewayConfig
) {
    private val LOG = Logger.getInstance(RemoteJupyterGatewayClient::class.java)

    /**
     * Tests connectivity to the remote Jupyter server.
     */
    suspend fun testConnection(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val endpoint = cleanUrl(config.baseUrl) + "/api/status"
            val conn = openConnection(endpoint, "GET")
            try {
                val code = conn.responseCode
                if (code in 200..299) {
                    val resp = readResponse(conn)
                    "Connected successfully (HTTP $code): $resp"
                } else {
                    throw IllegalStateException("Jupyter Server responded with HTTP $code: ${conn.responseMessage}")
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    /**
     * Lists active kernels currently running on the remote Jupyter server, returning failure when unreachable.
     */
    suspend fun listRunningKernelsResult(): Result<List<RemoteKernelInfo>> = withContext(Dispatchers.IO) {
        runCatching {
            val endpoint = cleanUrl(config.baseUrl) + "/api/kernels"
            val conn = openConnection(endpoint, "GET")
            try {
                if (conn.responseCode in 200..299) {
                    parseKernelsJson(readResponse(conn))
                } else {
                    throw IllegalStateException("HTTP ${conn.responseCode}: ${conn.responseMessage}")
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    /**
     * Lists active kernels currently running on the remote Jupyter server.
     */
    suspend fun listRunningKernels(): List<RemoteKernelInfo> = listRunningKernelsResult().getOrElse {
        LOG.warn("Failed to list remote kernels", it)
        emptyList()
    }

    /**
     * Lists available kernel specifications installed on the remote machine.
     */
    suspend fun listKernelSpecs(): List<RemoteKernelSpecInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val endpoint = cleanUrl(config.baseUrl) + "/api/kernelspecs"
            val conn = openConnection(endpoint, "GET")
            if (conn.responseCode in 200..299) {
                val json = readResponse(conn)
                parseKernelSpecsJson(json)
            } else {
                listOf(RemoteKernelSpecInfo("python3", "Python 3 (ipykernel - Remote)", "python"))
            }
        }.getOrElse {
            listOf(RemoteKernelSpecInfo("python3", "Python 3 (ipykernel - Remote)", "python"))
        }
    }

    /**
     * Starts a new kernel instance on the remote server.
     */
    suspend fun startRemoteKernel(specName: String = "python3"): Result<RemoteKernelInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val endpoint = cleanUrl(config.baseUrl) + "/api/kernels"
            val conn = openConnection(endpoint, "POST")
            try {
                conn.doOutput = true
                val payload = com.google.gson.Gson().toJson(mapOf("name" to specName))
                OutputStreamWriter(conn.outputStream).use { it.write(payload) }

                val code = conn.responseCode
                if (code in 200..299) {
                    val json = readResponse(conn)
                    parseSingleKernelJson(json)
                } else {
                    throw IllegalStateException("Failed to spawn remote kernel (HTTP $code): ${conn.responseMessage}")
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    /**
     * Interrupts an executing kernel on the remote server.
     */
    suspend fun interruptKernel(kernelId: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val encodedId = java.net.URLEncoder.encode(validateKernelId(kernelId), Charsets.UTF_8)
            val endpoint = cleanUrl(config.baseUrl) + "/api/kernels/$encodedId/interrupt"
            val conn = openConnection(endpoint, "POST")
            try {
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
    }

    /**
     * Restarts a kernel on the remote server.
     */
    suspend fun restartKernel(kernelId: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val encodedId = java.net.URLEncoder.encode(validateKernelId(kernelId), Charsets.UTF_8)
            val endpoint = cleanUrl(config.baseUrl) + "/api/kernels/$encodedId/restart"
            val conn = openConnection(endpoint, "POST")
            try {
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
    }

    /**
     * Terminates a kernel on the remote server.
     */
    suspend fun deleteKernel(kernelId: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val encodedId = java.net.URLEncoder.encode(validateKernelId(kernelId), Charsets.UTF_8)
            val endpoint = cleanUrl(config.baseUrl) + "/api/kernels/$encodedId"
            val conn = openConnection(endpoint, "DELETE")
            try {
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
    }

    private fun validateKernelId(kernelId: String): String {
        val trimmed = kernelId.trim()
        require(Regex("^[A-Za-z0-9._-]+$").matches(trimmed)) { "Invalid kernelId: $kernelId" }
        return trimmed
    }

    /**
     * Generates standard OpenSSH command for port-forwarding remote Jupyter or cloud instances.
     */
    fun generateSshTunnelCommand(): String {
        val safeUser = config.sshUser.trim().replace(Regex("[^A-Za-z0-9._-]"), "")
        val rawHost = config.sshHost.trim().let { if (it.contains("@")) it.substringAfter("@") else it }
        val safeHost = rawHost.replace(Regex("[^A-Za-z0-9.:_-]"), "")
        val safeKey = config.sshKeyPath?.takeIf { it.isNotBlank() }?.let { raw ->
            val sanitized = raw.replace("\"", "").replace("\n", "").replace("\r", "")
            " -i \"$sanitized\""
        } ?: ""
        return "ssh -N -L ${config.localForwardPort}:localhost:${config.remotePort} -p ${config.sshPort}$safeKey $safeUser@$safeHost"
    }

    internal fun buildChannelsWebSocketUri(kernelId: String): URI {
        val cleanBase = cleanUrl(config.baseUrl)
        val encodedId = java.net.URLEncoder.encode(validateKernelId(kernelId), Charsets.UTF_8)
        val httpUri = org.jormungandr.core.util.SecurityEscaper
            .validateHttpUri("$cleanBase/api/kernels/$encodedId/channels", blockLinkLocal = false)
            .getOrThrow()
        val wsScheme = if (httpUri.scheme.equals("https", ignoreCase = true)) "wss" else "ws"
        val portPart = if (httpUri.port != -1) ":${httpUri.port}" else ""
        val basePath = httpUri.rawPath
        return URI("$wsScheme://${httpUri.host}$portPart$basePath")
    }

    internal fun authToken(): String? = config.token?.takeIf { it.isNotBlank() }

    private fun openConnection(urlStr: String, method: String): HttpURLConnection {
        val uri = org.jormungandr.core.util.SecurityEscaper.validateHttpUri(urlStr, blockLinkLocal = false).getOrThrow()
        val conn = uri.toURL().openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = false
        conn.requestMethod = method
        conn.connectTimeout = 8000
        conn.readTimeout = 15000
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Accept", "application/json")

        config.token?.takeIf { it.isNotBlank() }?.let {
            conn.setRequestProperty("Authorization", "token $it")
        }

        return conn
    }

    private fun readResponse(conn: HttpURLConnection): String {
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream ?: conn.inputStream
        return BufferedReader(InputStreamReader(stream)).use { it.readText() }
    }

    private fun cleanUrl(url: String): String {
        return url.trimEnd('/')
    }

    private fun parseKernelsJson(json: String): List<RemoteKernelInfo> {
        val list = mutableListOf<RemoteKernelInfo>()
        runCatching {
            val arr = JsonParser.parseString(json).asJsonArray
            for (elem in arr) {
                val obj = elem.asJsonObject
                val id = obj.get("id")?.asString ?: continue
                val name = obj.get("name")?.asString ?: "python3"
                val state = obj.get("execution_state")?.asString ?: "idle"
                val connections = obj.get("connections")?.asInt ?: 1
                val lastActivity = obj.get("last_activity")?.asString ?: "Active"
                list.add(RemoteKernelInfo(id, name, state, connections, lastActivity))
            }
        }
        return list
    }

    private fun parseSingleKernelJson(json: String): RemoteKernelInfo {
        val obj = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull()
        val id = obj?.get("id")?.asString ?: UUID.randomUUID().toString()
        val name = obj?.get("name")?.asString ?: "python3"
        val state = obj?.get("execution_state")?.asString ?: "idle"
        val connections = obj?.get("connections")?.asInt ?: 1
        return RemoteKernelInfo(id, name, state, connections, "Started")
    }

    private fun parseKernelSpecsJson(json: String): List<RemoteKernelSpecInfo> {
        val list = mutableListOf<RemoteKernelSpecInfo>()
        runCatching {
            val root = JsonParser.parseString(json).asJsonObject
            val specsObj = root.getAsJsonObject("kernelspecs")
            if (specsObj != null) {
                for ((key, value) in specsObj.entrySet()) {
                    val entry = value.asJsonObject
                    val specObj = entry.getAsJsonObject("spec")
                    val name = entry.get("name")?.asString ?: key
                    val displayName = specObj?.get("display_name")?.asString ?: name
                    val language = specObj?.get("language")?.asString ?: "python"
                    list.add(RemoteKernelSpecInfo(name = name, displayName = displayName, language = language))
                }
            }
        }
        if (list.isEmpty()) {
            list.add(RemoteKernelSpecInfo("python3", "Python 3 (ipykernel)", "python"))
        }
        return list
    }
}

/**
 * KernelSession implementation backed by a remote Jupyter Server / Gateway
 * speaking Jupyter Messaging Protocol v5 over `/api/kernels/{id}/channels` WebSocket.
 */
class RemoteKernelSession(
    private val client: RemoteJupyterGatewayClient,
    override val spec: JupyterKernelSpec,
    private var remoteKernelId: String? = null
) : KernelSession {

    private val LOG = Logger.getInstance(RemoteKernelSession::class.java)
    private val gson = Gson()
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    override val id: String = remoteKernelId ?: UUID.randomUUID().toString()
    private val wsSessionId: String = UUID.randomUUID().toString()
    private val _status = MutableStateFlow(KernelStatus.DISCONNECTED)
    override val status: StateFlow<KernelStatus> = _status.asStateFlow()

    private var executionCounter = 0

    override suspend fun start(): Boolean {
        _status.value = KernelStatus.STARTING
        val spawnResult = client.startRemoteKernel(spec.id)
        return spawnResult.fold(
            onSuccess = { info ->
                remoteKernelId = info.id
                _status.value = KernelStatus.IDLE
                LOG.info("Remote kernel session started: ${info.id}")
                true
            },
            onFailure = { err ->
                LOG.warn("Failed to start remote kernel session", err)
                _status.value = KernelStatus.DEAD
                false
            }
        )
    }

    override suspend fun execute(code: String, onOutput: (CellOutput) -> Unit): ExecutionResult = withContext(Dispatchers.IO) {
        val kid = remoteKernelId
        if (kid == null) {
            return@withContext ExecutionResult(0, false, listOf(CellOutput.ErrorOutput("RemoteKernelError", "Kernel session is not active on remote server.", emptyList())))
        }

        _status.value = KernelStatus.BUSY
        val start = System.currentTimeMillis()
        executionCounter++
        val outputs = mutableListOf<CellOutput>()
        val msgId = UUID.randomUUID().toString()
        val doneSignal = CompletableDeferred<Boolean>()
        var reportedCount = executionCounter
        var hadError = false
        var webSocket: WebSocket? = null

        try {
            val wsUri = client.buildChannelsWebSocketUri(kid)
            val frameBuffer = StringBuilder()

            val listener = object : WebSocket.Listener {
                override fun onOpen(ws: WebSocket) {
                    ws.request(1)
                }

                override fun onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                    frameBuffer.append(data)
                    if (last) {
                        val payloadText = frameBuffer.toString()
                        frameBuffer.setLength(0)
                        runCatching {
                            val frame = JsonParser.parseString(payloadText).asJsonObject
                            val parentMsgId = frame.getAsJsonObject("parent_header")?.get("msg_id")?.asString
                            if (parentMsgId == null || parentMsgId == msgId) {
                                val header = frame.getAsJsonObject("header")
                                val msgType = header?.get("msg_type")?.asString ?: frame.get("msg_type")?.asString ?: ""
                                val content = frame.getAsJsonObject("content") ?: JsonObject()
                                when (msgType) {
                                    "stream" -> {
                                        val name = content.get("name")?.asString ?: "stdout"
                                        val text = content.get("text")?.asString ?: ""
                                        if (text.isNotEmpty()) {
                                            val out = CellOutput.StreamOutput(name, text)
                                            outputs.add(out)
                                            onOutput(out)
                                        }
                                    }
                                    "execute_result", "display_data" -> {
                                        val execCount = content.get("execution_count")?.asInt
                                        if (execCount != null) reportedCount = execCount
                                        val dataObj = content.getAsJsonObject("data") ?: JsonObject()
                                        val mimeData = mutableMapOf<String, String>()
                                        for ((mime, elem) in dataObj.entrySet()) {
                                            if (!elem.isJsonNull) {
                                                mimeData[mime] = if (elem.isJsonPrimitive) elem.asString else elem.toString()
                                            }
                                        }
                                        if (mimeData.isNotEmpty()) {
                                            val out = if (msgType == "execute_result") {
                                                CellOutput.ExecuteResultOutput(reportedCount, mimeData)
                                            } else {
                                                CellOutput.DisplayDataOutput(mimeData)
                                            }
                                            outputs.add(out)
                                            onOutput(out)
                                        }
                                    }
                                    "error" -> {
                                        hadError = true
                                        val ename = content.get("ename")?.asString ?: "RemoteExecutionError"
                                        val evalue = content.get("evalue")?.asString ?: ""
                                        val tb = content.getAsJsonArray("traceback")?.map { it.asString } ?: emptyList()
                                        val out = CellOutput.ErrorOutput(ename, evalue, tb)
                                        outputs.add(out)
                                        onOutput(out)
                                    }
                                    "execute_reply" -> {
                                        content.get("execution_count")?.asInt?.let { reportedCount = it }
                                        if (content.get("status")?.asString == "error") hadError = true
                                        if (!doneSignal.isCompleted) doneSignal.complete(!hadError)
                                    }
                                    "status" -> {
                                        if (content.get("execution_state")?.asString == "idle" && parentMsgId == msgId) {
                                            if (!doneSignal.isCompleted) doneSignal.complete(!hadError)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    ws.request(1)
                    return null
                }

                override fun onError(ws: WebSocket, error: Throwable) {
                    if (!doneSignal.isCompleted) doneSignal.completeExceptionally(error)
                }

                override fun onClose(ws: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
                    if (!doneSignal.isCompleted) doneSignal.complete(!hadError)
                    return null
                }
            }

            val builder = httpClient.newWebSocketBuilder()
            client.authToken()?.let { token -> builder.header("Authorization", "token $token") }
            webSocket = builder.buildAsync(wsUri, listener).get()

            val requestEnvelope = mapOf(
                "header" to mapOf(
                    "msg_id" to msgId,
                    "username" to "jormungandr",
                    "session" to wsSessionId,
                    "date" to Instant.now().toString(),
                    "msg_type" to "execute_request",
                    "version" to "5.3"
                ),
                "parent_header" to emptyMap<String, Any>(),
                "metadata" to emptyMap<String, Any>(),
                "content" to mapOf(
                    "code" to code,
                    "silent" to false,
                    "store_history" to true,
                    "user_expressions" to emptyMap<String, Any>(),
                    "allow_stdin" to false,
                    "stop_on_error" to true
                ),
                "buffers" to emptyList<Any>(),
                "channel" to "shell"
            )
            webSocket.sendText(gson.toJson(requestEnvelope), true).get()

            val ok = withTimeout(60_000L) { doneSignal.await() }
            _status.value = KernelStatus.IDLE
            ExecutionResult(
                executionCount = reportedCount,
                isSuccess = ok && !hadError,
                outputs = outputs,
                durationMs = System.currentTimeMillis() - start
            )
        } catch (ex: Exception) {
            LOG.warn("Remote WebSocket execution failed for kernel $kid", ex)
            val unwrapped = (ex as? java.util.concurrent.ExecutionException)?.cause ?: ex
            val detail = if (unwrapped is java.net.http.WebSocketHandshakeException) {
                "WebSocket handshake failed (HTTP ${unwrapped.response?.statusCode()}): ${unwrapped.cause?.message ?: unwrapped.message} headers=${unwrapped.response?.headers()?.map()}"
            } else {
                unwrapped.message ?: unwrapped.javaClass.simpleName
            }
            val errOut = CellOutput.ErrorOutput(
                "RemoteExecutionError",
                detail,
                emptyList()
            )
            outputs.add(errOut)
            onOutput(errOut)
            _status.value = KernelStatus.IDLE
            ExecutionResult(
                executionCount = reportedCount,
                isSuccess = false,
                outputs = outputs,
                durationMs = System.currentTimeMillis() - start
            )
        } finally {
            runCatching { webSocket?.sendClose(WebSocket.NORMAL_CLOSURE, "done") }
        }
    }

    override suspend fun interrupt() {
        remoteKernelId?.let { client.interruptKernel(it) }
    }

    override suspend fun restart(): Boolean {
        _status.value = KernelStatus.RESTARTING
        val success = remoteKernelId?.let { client.restartKernel(it) } ?: false
        _status.value = if (success) KernelStatus.IDLE else KernelStatus.DEAD
        return success
    }

    override suspend fun shutdown() {
        remoteKernelId?.let { client.deleteKernel(it) }
        _status.value = KernelStatus.DISCONNECTED
    }
}
