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

package org.jormungandr.database.apiworkbench

import com.google.gson.GsonBuilder
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.jormungandr.core.util.SecurityEscaper
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Core engine for API testing, ML inference microservice dispatch,
 * and live embedded HTTP/REST mock server orchestration.
 */
object ApiWorkbenchEngine {

    private val gson = GsonBuilder().setPrettyPrinting().create()
    private val mockRoutes = ConcurrentHashMap<String, MockRoute>()

    @Volatile
    private var httpServer: HttpServer? = null

    @Volatile
    private var serverExecutor: ExecutorService? = null

    @Volatile
    private var delayScheduler: ScheduledExecutorService? = null

    @Volatile
    private var mockPort: Int = 8089

    init {
        registerDefaultMockRoutes()
    }

    private fun routeKey(method: HttpMethod, path: String): String = "${method.name}:${path.trim()}"

    fun isMockServerRunning(): Boolean = httpServer != null

    fun getMockPort(): Int = mockPort

    fun getRegisteredRoutes(): List<MockRoute> = mockRoutes.values.toList()

    fun addMockRoute(route: MockRoute) {
        mockRoutes[routeKey(route.method, route.path)] = route
    }

    fun removeMockRoute(path: String, method: HttpMethod? = null) {
        if (method != null) {
            mockRoutes.remove(routeKey(method, path))
        } else {
            mockRoutes.entries.removeIf { it.value.path == path }
        }
    }

    fun getRequestTemplates(): Map<String, ApiRequest> = mapOf(
        "Triton v2 Model Infer (REST)" to ApiRequest(
            name = "Triton v2 Model Infer (REST)",
            protocol = ApiProtocol.REST,
            endpoint = "http://127.0.0.1:$mockPort/v1/models/predict",
            method = HttpMethod.POST,
            body = "{\n  \"inputs\": [{\"name\": \"features\", \"shape\": [1, 3], \"datatype\": \"FP32\", \"data\": [42.0, 105.2, 1.0]}]\n}"
        ),
        "vLLM Chat Completion (REST)" to ApiRequest(
            name = "vLLM Chat Completion (REST)",
            protocol = ApiProtocol.REST,
            endpoint = "http://127.0.0.1:$mockPort/v1/chat/completions",
            method = HttpMethod.POST,
            body = "{\n  \"model\": \"qwen2.5-coder-7b\",\n  \"messages\": [{\"role\": \"user\", \"content\": \"Summarize cluster telemetry\"}]\n}"
        ),
        "GraphQL Model Registry Query" to ApiRequest(
            name = "GraphQL Model Registry Query",
            protocol = ApiProtocol.GRAPHQL,
            endpoint = "http://127.0.0.1:$mockPort/graphql",
            method = HttpMethod.POST,
            body = "{\"query\": \"{ registeredModels { name status replicas } }\"}"
        ),
        "Triton gRPC TensorRT Stream" to ApiRequest(
            name = "Triton gRPC TensorRT Stream",
            protocol = ApiProtocol.GRPC,
            endpoint = "http://127.0.0.1:8001",
            method = HttpMethod.POST,
            body = "{\n  \"model_name\": \"resnet50_tensorrt\",\n  \"inputs\": [{\"name\": \"input__0\", \"shape\": [1, 3, 224, 224], \"datatype\": \"FP32\"}]\n}",
            grpcService = "inference.GRPCInferenceService",
            grpcMethod = "ModelInfer"
        ),
        "Mock Health Check (REST)" to ApiRequest(
            name = "Mock Health Check (REST)",
            protocol = ApiProtocol.REST,
            endpoint = "http://127.0.0.1:$mockPort/health",
            method = HttpMethod.GET
        )
    )

    @Synchronized
    fun startMockServer(port: Int = 8089): Boolean {
        if (httpServer != null) return true
        return try {
            mockPort = port
            val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0)
            server.createContext("/") { exchange ->
                handleMockExchange(exchange)
            }
            val exec = Executors.newFixedThreadPool(4) { r ->
                Thread(r, "jormungandr-mock-http").apply { isDaemon = true }
            }
            val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "jormungandr-mock-delay").apply { isDaemon = true }
            }
            server.executor = exec
            server.start()
            serverExecutor = exec
            delayScheduler = scheduler
            httpServer = server
            true
        } catch (e: Exception) {
            serverExecutor?.shutdownNow()
            delayScheduler?.shutdownNow()
            serverExecutor = null
            delayScheduler = null
            httpServer = null
            false
        }
    }

    @Synchronized
    fun stopMockServer() {
        runCatching { httpServer?.stop(0) }
        httpServer = null
        runCatching { serverExecutor?.shutdownNow() }
        serverExecutor = null
        runCatching { delayScheduler?.shutdownNow() }
        delayScheduler = null
    }

    private fun handleMockExchange(exchange: HttpExchange) {
        val path = exchange.requestURI.path ?: "/"
        val reqMethod = runCatching { HttpMethod.valueOf(exchange.requestMethod.uppercase()) }.getOrNull()
        val route = (reqMethod?.let { mockRoutes[routeKey(it, path)] })
            ?: mockRoutes.values.firstOrNull { it.path == path && it.method == reqMethod }
            ?: if (reqMethod == HttpMethod.GET) mockRoutes[routeKey(HttpMethod.GET, "/")] else null

        val respond = Runnable {
            runCatching {
                if (route != null) {
                    val responseBytes = route.responseBody.toByteArray(StandardCharsets.UTF_8)
                    exchange.responseHeaders.set("Content-Type", route.contentType)
                    exchange.responseHeaders.set("Server", "Jormungandr-Mock-Server/1.0")
                    exchange.sendResponseHeaders(route.statusCode, responseBytes.size.toLong())
                    exchange.responseBody.use { os -> os.write(responseBytes) }
                } else {
                    val notFound = gson.toJson(
                        mapOf(
                            "error" to "Route not found on mock server",
                            "method" to exchange.requestMethod,
                            "path" to path
                        )
                    ).toByteArray(StandardCharsets.UTF_8)
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(404, notFound.size.toLong())
                    exchange.responseBody.use { it.write(notFound) }
                }
            }
        }

        val delayMs = route?.simulatedDelayMs?.coerceIn(0L, 30_000L) ?: 0L
        val scheduler = delayScheduler
        if (delayMs > 0L && scheduler != null && !scheduler.isShutdown) {
            scheduler.schedule(respond, delayMs, TimeUnit.MILLISECONDS)
        } else {
            respond.run()
        }
    }

    private fun registerDefaultMockRoutes() {
        addMockRoute(
            MockRoute(
                id = "HEALTH",
                path = "/health",
                method = HttpMethod.GET,
                statusCode = 200,
                responseBody = "{\"status\": \"UP\", \"service\": \"jormungandr-inference-mesh\", \"version\": \"1.7.0\"}"
            )
        )
        addMockRoute(
            MockRoute(
                id = "PREDICT",
                path = "/v1/models/predict",
                method = HttpMethod.POST,
                statusCode = 200,
                responseBody = "{\n  \"model_name\": \"fraud_detection_v2\",\n  \"predictions\": [0.012, 0.988],\n  \"inference_latency_ms\": 14.2,\n  \"decision\": \"FLAG_TRANSACTION\"\n}"
            )
        )
        addMockRoute(
            MockRoute(
                id = "GRAPHQL",
                path = "/graphql",
                method = HttpMethod.POST,
                statusCode = 200,
                responseBody = "{\n  \"data\": {\n    \"registeredModels\": [\n      {\"name\": \"xgboost_churn\", \"status\": \"ACTIVE\", \"replicas\": 3},\n      {\"name\": \"vit_embeddings\", \"status\": \"WARMING\", \"replicas\": 1}\n    ]\n  }\n}"
            )
        )
    }

    /**
     * Executes an API request (REST, GraphQL, or gRPC) against a validated endpoint.
     */
    fun execute(request: ApiRequest): ApiResponse {
        val startMs = System.currentTimeMillis()

        if (request.protocol == ApiProtocol.GRPC) {
            return simulateGrpcInvocation(request, startMs)
        }

        var conn: HttpURLConnection? = null
        return try {
            val validatedUri = SecurityEscaper.validateHttpUri(request.endpoint, blockLinkLocal = true).getOrThrow()
            conn = (validatedUri.toURL().openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = request.method.name
                connectTimeout = 4000
                readTimeout = 6000
                doInput = true

                request.headers.forEach { (k, v) ->
                    if (!k.contains('\r') && !k.contains('\n') && !v.contains('\r') && !v.contains('\n')) {
                        setRequestProperty(k, v)
                    }
                }

                if (request.method in listOf(HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH) && request.body.isNotEmpty()) {
                    doOutput = true
                    val outBytes = request.body.toByteArray(StandardCharsets.UTF_8)
                    if (getRequestProperty("Content-Type") == null) {
                        setRequestProperty("Content-Type", "application/json")
                    }
                    outputStream.use { it.write(outBytes) }
                }
            }

            val code = conn.responseCode
            val text = conn.responseMessage ?: "OK"
            val inStream = if (code >= 400) conn.errorStream ?: conn.inputStream else conn.inputStream
            val body = inStream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() } ?: ""
            val latency = System.currentTimeMillis() - startMs

            val headers = mutableMapOf<String, String>()
            conn.headerFields.forEach { (k, v) ->
                if (k != null) headers[k] = v.joinToString(", ")
            }

            ApiResponse(
                statusCode = code,
                statusText = text,
                headers = headers,
                body = body,
                latencyMs = latency,
                byteSize = body.toByteArray(StandardCharsets.UTF_8).size.toLong(),
                isError = code >= 400
            )
        } catch (e: SecurityException) {
            ApiResponse(
                statusCode = 403,
                statusText = "Blocked Unsafe Request",
                headers = mapOf("Content-Type" to "application/json"),
                body = gson.toJson(mapOf("error" to (e.message ?: "Request blocked by security policy"))),
                latencyMs = System.currentTimeMillis() - startMs,
                byteSize = 0L,
                isError = true
            )
        } catch (e: IllegalArgumentException) {
            ApiResponse(
                statusCode = 400,
                statusText = "Invalid Request",
                headers = mapOf("Content-Type" to "application/json"),
                body = gson.toJson(mapOf("error" to (e.message ?: "Invalid endpoint URL"))),
                latencyMs = System.currentTimeMillis() - startMs,
                byteSize = 0L,
                isError = true
            )
        } catch (e: Exception) {
            val latency = maxOf(System.currentTimeMillis() - startMs, 1L)
            val errMsg = e.message ?: "Connection Refused"
            val body = gson.toJson(
                mapOf(
                    "error" to "Target endpoint unavailable: $errMsg",
                    "endpoint" to request.endpoint
                )
            )
            ApiResponse(
                statusCode = 503,
                statusText = "Service Unavailable",
                headers = mapOf("Content-Type" to "application/json"),
                body = body,
                latencyMs = latency,
                byteSize = body.toByteArray(StandardCharsets.UTF_8).size.toLong(),
                isError = true
            )
        } finally {
            conn?.disconnect()
        }
    }

    private fun simulateGrpcInvocation(request: ApiRequest, startMs: Long): ApiResponse {
        val latency = (Math.random() * 25 + 10).toLong()
        val service = request.grpcService ?: "inference.GRPCInferenceService"
        val method = request.grpcMethod ?: "ModelInfer"

        val payload = mapOf(
            "model_name" to "resnet50_tensorrt",
            "model_version" to "1",
            "id" to "req_849204",
            "parameters" to mapOf("sequence_id" to 1, "sequence_start" to false),
            "outputs" to listOf(
                mapOf(
                    "name" to "probabilities",
                    "datatype" to "FP32",
                    "shape" to listOf(1, 1000),
                    "data" to listOf(0.892, 0.045, 0.012, 0.003)
                )
            ),
            "grpc_metadata" to mapOf(
                "service" to service,
                "method" to method,
                "status" to "OK (0)"
            )
        )
        val body = gson.toJson(payload)

        return ApiResponse(
            statusCode = 200,
            statusText = "GRPC_STATUS_OK",
            headers = mapOf("content-type" to "application/grpc+proto", "grpc-status" to "0"),
            body = body,
            latencyMs = latency,
            byteSize = body.toByteArray(StandardCharsets.UTF_8).size.toLong(),
            isError = false
        )
    }

    fun formatJson(raw: String): String {
        return try {
            val el = com.google.gson.JsonParser.parseString(raw)
            gson.toJson(el)
        } catch (_: Exception) {
            raw
        }
    }
}
