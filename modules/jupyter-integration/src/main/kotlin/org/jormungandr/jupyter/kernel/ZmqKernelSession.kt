package org.jormungandr.jupyter.kernel

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.logger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jormungandr.jupyter.model.CellOutput
import org.jormungandr.jupyter.model.JupyterKernelSpec
import org.zeromq.SocketType
import org.zeromq.ZContext
import org.zeromq.ZMQ
import java.io.File
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private val LOG = logger<ZmqKernelSession>()

/**
 * Native Jupyter Kernel Session communicating over ZeroMQ via JeroMQ.
 * Implements standard Jupyter Wire Protocol 5.3:
 * - 5 socket channels (Shell, IOPub, Control, Stdin, Heartbeat)
 * - HMAC-SHA256 message signing
 * - Asynchronous streaming outputs and rich MIME display data
 * - Non-blocking process stream draining and race-free completion coordination.
 */
class ZmqKernelSession(
    override val spec: JupyterKernelSpec
) : KernelSession {

    override val id: String = UUID.randomUUID().toString()

    private val _status = MutableStateFlow(KernelStatus.DISCONNECTED)
    override val status: StateFlow<KernelStatus> = _status.asStateFlow()

    private val gson = Gson()
    private val executionCounter = AtomicInteger(1)
    private var sessionScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val lifecycleMutex = Mutex()
    private val socketSendLock = Any()

    private var zContext: ZContext? = null
    private var shellSocket: ZMQ.Socket? = null
    private var iopubSocket: ZMQ.Socket? = null
    private var controlSocket: ZMQ.Socket? = null
    private var hbSocket: ZMQ.Socket? = null

    private var kernelProcess: Process? = null
    private var connectionFile: File? = null

    private var hmacKey: String = ""
    private var secretKeySpec: SecretKeySpec? = null

    private data class ReplyHolder(val count: Int, val isOk: Boolean)
    private val pendingExecutions = ConcurrentHashMap<String, CompletableDeferred<ExecutionResult>>()
    private val pendingReplies = ConcurrentHashMap<String, ReplyHolder>()
    private val outputListeners = ConcurrentHashMap<String, (CellOutput) -> Unit>()
    private val executionOutputs = ConcurrentHashMap<String, MutableList<CellOutput>>()

    override suspend fun start(): Boolean = withContext(Dispatchers.IO) {
        lifecycleMutex.withLock {
            if (_status.value.isRunning && kernelProcess?.isAlive == true) return@withLock true
            if (!sessionScope.isActive) {
                sessionScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            }
            _status.value = KernelStatus.STARTING

        try {
            // 1. Allocate 5 available TCP ports
            val shellPort = findFreePort()
            val iopubPort = findFreePort()
            val stdinPort = findFreePort()
            val controlPort = findFreePort()
            val hbPort = findFreePort()

            hmacKey = UUID.randomUUID().toString()
            secretKeySpec = SecretKeySpec(hmacKey.toByteArray(StandardCharsets.UTF_8), "HmacSHA256")

            // 2. Generate connection_file.json
            val connObj = JsonObject().apply {
                addProperty("transport", "tcp")
                addProperty("ip", "127.0.0.1")
                addProperty("shell_port", shellPort)
                addProperty("iopub_port", iopubPort)
                addProperty("stdin_port", stdinPort)
                addProperty("control_port", controlPort)
                addProperty("hb_port", hbPort)
                addProperty("signature_scheme", "hmac-sha256")
                addProperty("key", hmacKey)
            }

            val connFile = File.createTempFile("jormungandr_kernel_", ".json")
            connFile.setReadable(false, false)
            connFile.setReadable(true, true)
            connFile.setWritable(false, false)
            connFile.setWritable(true, true)
            connFile.deleteOnExit()
            connFile.writeText(gson.toJson(connObj), Charsets.UTF_8)
            connectionFile = connFile

            // 3. Resolve python executable and spawn Kernel Process
            val pyExe = KernelDiscovery.findPythonExecutable()
            val resolvedArgv = spec.argv.mapIndexed { idx, arg ->
                if (idx == 0 && (arg.equals("python", ignoreCase = true) || arg.equals("python3", ignoreCase = true) || arg.equals("py", ignoreCase = true))) {
                    pyExe
                } else {
                    arg
                }
            }
            val cmd = resolvedArgv.map { it.replace("{connection_file}", connFile.absolutePath) }
            val pb = ProcessBuilder(cmd)
            pb.environment().putAll(spec.env)
            pb.environment()["PYTHONIOENCODING"] = "utf-8"
            pb.environment()["PYTHONUTF8"] = "1"
            pb.redirectErrorStream(false)

            LOG.info("Launching Jupyter kernel process: ${cmd.joinToString(" ")}")
            val proc = pb.start()
            kernelProcess = proc

            // Drain stdout and stderr asynchronously so pipes never buffer-lock
            sessionScope.launch(Dispatchers.IO) {
                runCatching {
                    val r = proc.inputStream.bufferedReader(StandardCharsets.UTF_8)
                    while (isActive && proc.isAlive) {
                        val line = r.readLine() ?: break
                        LOG.debug("Kernel stdout: $line")
                    }
                }
            }
            sessionScope.launch(Dispatchers.IO) {
                runCatching {
                    val r = proc.errorStream.bufferedReader(StandardCharsets.UTF_8)
                    while (isActive && proc.isAlive) {
                        val line = r.readLine() ?: break
                        LOG.debug("Kernel stderr: $line")
                    }
                }
            }

            // Verify process stays alive
            delay(400)
            if (!proc.isAlive) {
                LOG.error("Jupyter kernel process terminated prematurely with exit code: ${proc.exitValue()}")
                _status.value = KernelStatus.DEAD
                return@withLock false
            }

            // 4. Initialize ZeroMQ sockets via JeroMQ
            val ctx = ZContext()
            zContext = ctx

            val shell = ctx.createSocket(SocketType.DEALER).apply {
                receiveTimeOut = 500
                sendTimeOut = 500
                linger = 0
            }
            shell.connect("tcp://127.0.0.1:$shellPort")
            shellSocket = shell

            val iopub = ctx.createSocket(SocketType.SUB).apply {
                receiveTimeOut = 500
                linger = 0
            }
            iopub.connect("tcp://127.0.0.1:$iopubPort")
            iopub.subscribe("") // Subscribe to all topics
            iopubSocket = iopub

            val control = ctx.createSocket(SocketType.DEALER).apply {
                receiveTimeOut = 500
                sendTimeOut = 500
                linger = 0
            }
            control.connect("tcp://127.0.0.1:$controlPort")
            controlSocket = control

            val hb = ctx.createSocket(SocketType.REQ).apply {
                receiveTimeOut = 500
                sendTimeOut = 500
                linger = 0
            }
            hb.connect("tcp://127.0.0.1:$hbPort")
            hbSocket = hb

            // 5. Start background listeners for IOPub, Shell, and Heartbeat channels
            startIopubListener(iopub)
            startShellListener(shell)
            startHeartbeatWatchdog(hb)
            bootstrapKernel()

            _status.value = KernelStatus.IDLE
            LOG.info("ZmqKernelSession connected successfully (PID=${proc.pid()}).")
            true
        } catch (e: Exception) {
            _status.value = KernelStatus.DEAD
            LOG.error("Failed to start ZmqKernelSession", e)
            false
        }
        }
    }

    override suspend fun execute(code: String, onOutput: (CellOutput) -> Unit): ExecutionResult = withContext(Dispatchers.IO) {
        if (kernelProcess == null || kernelProcess?.isAlive != true) {
            val started = start()
            if (!started) {
                val err = CellOutput.ErrorOutput("KernelError", "Kernel process is not alive", emptyList())
                onOutput(err)
                return@withContext ExecutionResult(0, false, listOf(err))
            }
        }

        val msgId = UUID.randomUUID().toString()
        val currentExecCount = executionCounter.getAndIncrement()
        val deferred = CompletableDeferred<ExecutionResult>()

        pendingExecutions[msgId] = deferred
        outputListeners[msgId] = onOutput
        executionOutputs[msgId] = java.util.Collections.synchronizedList(mutableListOf())

        val header = JsonObject().apply {
            addProperty("msg_id", msgId)
            addProperty("username", "jormungandr")
            addProperty("session", id)
            addProperty("date", Instant.now().toString())
            addProperty("msg_type", "execute_request")
            addProperty("version", "5.3")
        }

        val content = JsonObject().apply {
            addProperty("code", code)
            addProperty("silent", false)
            addProperty("store_history", true)
            add("user_expressions", JsonObject())
            addProperty("allow_stdin", false)
            addProperty("stop_on_error", true)
        }

        synchronized(socketSendLock) {
            sendMessage(shellSocket!!, header, content)
        }
        _status.value = KernelStatus.BUSY

        try {
            // Await execution reply and all streamed outputs
            val result = withTimeout(120_000L) {
                deferred.await()
            }
            _status.value = KernelStatus.IDLE
            result
        } catch (e: TimeoutCancellationException) {
            _status.value = KernelStatus.IDLE
            val err = CellOutput.ErrorOutput("TimeoutError", "Cell execution timed out after 120 seconds", emptyList())
            onOutput(err)
            ExecutionResult(currentExecCount, false, listOf(err))
        } finally {
            pendingExecutions.remove(msgId)
            pendingReplies.remove(msgId)
            outputListeners.remove(msgId)
            executionOutputs.remove(msgId)
        }
    }

    override suspend fun interrupt() = withContext(Dispatchers.IO) {
        LOG.info("Interrupting kernel via Control channel...")
        val ctrl = controlSocket
        if (ctrl != null) {
            val header = JsonObject().apply {
                addProperty("msg_id", UUID.randomUUID().toString())
                addProperty("username", "jormungandr")
                addProperty("session", id)
                addProperty("date", Instant.now().toString())
                addProperty("msg_type", "interrupt_request")
                addProperty("version", "5.3")
            }
            synchronized(socketSendLock) {
                sendMessage(ctrl, header, JsonObject())
            }
        }
        Unit
    }

    override suspend fun restart(): Boolean = withContext(Dispatchers.IO) {
        _status.value = KernelStatus.RESTARTING
        shutdown()
        executionCounter.set(1)
        start()
    }

    override suspend fun shutdown() = withContext(Dispatchers.IO) {
        lifecycleMutex.withLock {
            _status.value = KernelStatus.DISCONNECTED
            sessionScope.cancel()
            pendingExecutions.values.forEach { d ->
                if (!d.isCompleted) {
                    d.complete(ExecutionResult(0, false, listOf(CellOutput.ErrorOutput("KernelShutdown", "Kernel was shut down.", emptyList()))))
                }
            }

            runCatching {
                val ctrl = controlSocket
                if (ctrl != null) {
                    val header = JsonObject().apply {
                        addProperty("msg_id", UUID.randomUUID().toString())
                        addProperty("username", "jormungandr")
                        addProperty("session", id)
                        addProperty("date", Instant.now().toString())
                        addProperty("msg_type", "shutdown_request")
                        addProperty("version", "5.3")
                    }
                    val content = JsonObject().apply { addProperty("restart", false) }
                    synchronized(socketSendLock) {
                        sendMessage(ctrl, header, content)
                    }
                }
            }

        kernelProcess?.destroyForcibly()
        kernelProcess = null

        runCatching { shellSocket?.close() }
        runCatching { iopubSocket?.close() }
        runCatching { controlSocket?.close() }
        runCatching { hbSocket?.close() }
        shellSocket = null
        iopubSocket = null
        controlSocket = null
        hbSocket = null

        runCatching { zContext?.close() }
        zContext = null

        connectionFile?.delete()
        connectionFile = null
        }
    }

    private fun startIopubListener(iopub: ZMQ.Socket) {
        sessionScope.launch(Dispatchers.IO) {
            while (isActive) {
                val frames = receiveMultipartMessage(iopub) ?: continue

                val msgType = frames.header.get("msg_type")?.asString ?: continue
                val parentMsgId = frames.parentHeader.get("msg_id")?.asString ?: ""
                val listener = outputListeners[parentMsgId]
                val outputList = executionOutputs[parentMsgId]

                when (msgType) {
                    "status" -> {
                        val state = frames.content.get("execution_state")?.asString
                        if (state == "idle") {
                            _status.value = KernelStatus.IDLE
                            // If shell already replied, complete execution now that IOPub is idle
                            val reply = pendingReplies[parentMsgId]
                            val deferred = pendingExecutions[parentMsgId]
                            if (reply != null && deferred != null && !deferred.isCompleted) {
                                val outs = outputList?.let { synchronized(it) { it.toList() } } ?: emptyList()
                                deferred.complete(ExecutionResult(reply.count, reply.isOk, outs))
                            }
                        } else if (state == "busy") {
                            _status.value = KernelStatus.BUSY
                        }
                    }
                    "stream" -> {
                        val name = frames.content.get("name")?.asString ?: "stdout"
                        val text = frames.content.get("text")?.asString ?: ""
                        if (text.contains(JupyterIdeActionBridge.TOKEN_START)) {
                            val nonTokenLines = mutableListOf<String>()
                            for (l in text.lines()) {
                                if (l.contains(JupyterIdeActionBridge.TOKEN_START) && l.contains(JupyterIdeActionBridge.TOKEN_END)) {
                                    JupyterIdeActionBridge.processLine(l) { cardOutput ->
                                        outputList?.add(cardOutput)
                                        listener?.invoke(cardOutput)
                                    }
                                } else if (l.isNotBlank()) {
                                    nonTokenLines.add(l)
                                }
                            }
                            if (nonTokenLines.isNotEmpty()) {
                                val remaining = nonTokenLines.joinToString("\n") + "\n"
                                val streamOut = CellOutput.StreamOutput(name, remaining)
                                outputList?.add(streamOut)
                                listener?.invoke(streamOut)
                            }
                        } else {
                            val streamOut = CellOutput.StreamOutput(name, text)
                            outputList?.add(streamOut)
                            listener?.invoke(streamOut)
                        }
                    }
                    "execute_result" -> {
                        val count = frames.content.get("execution_count")?.asInt ?: 1
                        val data = parseData(frames.content.getAsJsonObject("data"))
                        val meta = parseData(frames.content.getAsJsonObject("metadata"))
                        val resultOut = CellOutput.ExecuteResultOutput(count, data, meta)
                        outputList?.add(resultOut)
                        listener?.invoke(resultOut)
                    }
                    "display_data" -> {
                        val data = parseData(frames.content.getAsJsonObject("data"))
                        val meta = parseData(frames.content.getAsJsonObject("metadata"))
                        val displayOut = CellOutput.DisplayDataOutput(data, meta)
                        outputList?.add(displayOut)
                        listener?.invoke(displayOut)
                    }
                    "error" -> {
                        val ename = frames.content.get("ename")?.asString ?: "Error"
                        val evalue = frames.content.get("evalue")?.asString ?: ""
                        val tb = mutableListOf<String>()
                        if (frames.content.has("traceback") && frames.content.get("traceback").isJsonArray) {
                            for (t in frames.content.getAsJsonArray("traceback")) tb.add(t.asString)
                        }
                        val errOut = CellOutput.ErrorOutput(ename, evalue, tb)
                        outputList?.add(errOut)
                        listener?.invoke(errOut)
                    }
                }
            }
        }
    }

    private fun startShellListener(shell: ZMQ.Socket) {
        sessionScope.launch(Dispatchers.IO) {
            while (isActive) {
                val frames = receiveMultipartMessage(shell) ?: continue
                val msgType = frames.header.get("msg_type")?.asString ?: continue

                if (msgType == "execute_reply") {
                    val parentMsgId = frames.parentHeader.get("msg_id")?.asString ?: ""
                    val statusStr = frames.content.get("status")?.asString ?: "ok"
                    val count = frames.content.get("execution_count")?.asInt ?: 1
                    val deferred = pendingExecutions[parentMsgId]
                    val isOk = statusStr == "ok"

                    pendingReplies[parentMsgId] = ReplyHolder(count, isOk)

                    // Grace delay: wait up to 250ms for IOPub status:idle to flush remaining outputs
                    launch {
                        delay(250)
                        val outs = executionOutputs[parentMsgId]?.let { synchronized(it) { it.toList() } } ?: emptyList()
                        deferred?.complete(ExecutionResult(count, isOk, outs))
                    }
                }
            }
        }
    }

    private fun startHeartbeatWatchdog(hb: ZMQ.Socket) {
        sessionScope.launch(Dispatchers.IO) {
            val pingPayload = "PING".toByteArray(Charsets.UTF_8)
            var consecutiveFailures = 0
            while (isActive) {
                delay(3000)
                if (kernelProcess == null || kernelProcess?.isAlive != true) break
                val sent = runCatching { hb.send(pingPayload, 0) }.getOrDefault(false)
                if (sent) {
                    val reply = runCatching { hb.recv(0) }.getOrNull()
                    if (reply != null && reply.contentEquals(pingPayload)) {
                        consecutiveFailures = 0
                        if (_status.value == KernelStatus.UNRESPONSIVE) {
                            _status.value = KernelStatus.IDLE
                        }
                    } else {
                        consecutiveFailures++
                    }
                } else {
                    consecutiveFailures++
                }

                if (consecutiveFailures >= 3 && _status.value != KernelStatus.DEAD) {
                    LOG.warn("Kernel heartbeat missed $consecutiveFailures pings - marking UNRESPONSIVE")
                    _status.value = KernelStatus.UNRESPONSIVE
                }
            }
        }
    }

    private data class ParsedJupyterMessage(
        val identities: List<ByteArray>,
        val header: JsonObject,
        val parentHeader: JsonObject,
        val metadata: JsonObject,
        val content: JsonObject
    )

    private fun receiveMultipartMessage(socket: ZMQ.Socket): ParsedJupyterMessage? {
        return runCatching {
            val identities = mutableListOf<ByteArray>()
            while (true) {
                val frame = socket.recv() ?: return@runCatching null
                if (frame.contentEquals(DELIMITER)) break
                identities.add(frame)
            }

            val sig = socket.recvStr() ?: return@runCatching null
            val headerStr = socket.recvStr() ?: return@runCatching null
            val parentHeaderStr = socket.recvStr() ?: return@runCatching null
            val metadataStr = socket.recvStr() ?: return@runCatching null
            val contentStr = socket.recvStr() ?: return@runCatching null

            // Drain any extra raw binary buffers if present
            while (socket.hasReceiveMore()) {
                socket.recv()
            }

            if (secretKeySpec != null) {
                val expectedSig = computeHmac(headerStr, parentHeaderStr, metadataStr, contentStr)
                val sigBytes = sig.lowercase().toByteArray(StandardCharsets.UTF_8)
                val expectedBytes = expectedSig.lowercase().toByteArray(StandardCharsets.UTF_8)
                if (!java.security.MessageDigest.isEqual(sigBytes, expectedBytes)) {
                    LOG.warn("Rejected ZMQ message with invalid HMAC signature on session $id")
                    return@runCatching null
                }
            }

            val header = JsonParser.parseString(headerStr).asJsonObject
            val parentHeader = if (parentHeaderStr.isNotBlank()) JsonParser.parseString(parentHeaderStr).asJsonObject else JsonObject()
            val metadata = if (metadataStr.isNotBlank()) JsonParser.parseString(metadataStr).asJsonObject else JsonObject()
            val content = if (contentStr.isNotBlank()) JsonParser.parseString(contentStr).asJsonObject else JsonObject()

            ParsedJupyterMessage(identities, header, parentHeader, metadata, content)
        }.getOrNull()
    }

    private fun sendMessage(
        socket: ZMQ.Socket,
        header: JsonObject,
        content: JsonObject,
        parentHeader: JsonObject = JsonObject(),
        metadata: JsonObject = JsonObject()
    ) {
        val headerStr = gson.toJson(header)
        val parentHeaderStr = gson.toJson(parentHeader)
        val metaStr = gson.toJson(metadata)
        val contentStr = gson.toJson(content)

        val signature = computeHmac(headerStr, parentHeaderStr, metaStr, contentStr)

        socket.send(DELIMITER, ZMQ.SNDMORE)
        socket.send(signature, ZMQ.SNDMORE)
        socket.send(headerStr, ZMQ.SNDMORE)
        socket.send(parentHeaderStr, ZMQ.SNDMORE)
        socket.send(metaStr, ZMQ.SNDMORE)
        socket.send(contentStr, 0)
    }

    private fun computeHmac(vararg parts: String): String {
        val key = secretKeySpec ?: return ""
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(key)
        for (part in parts) {
            mac.update(part.toByteArray(StandardCharsets.UTF_8))
        }
        val digest = mac.doFinal()
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun parseData(obj: JsonObject?): Map<String, Any> {
        if (obj == null) return emptyMap()
        val result = mutableMapOf<String, Any>()
        for ((k, v) in obj.entrySet()) {
            if (v.isJsonPrimitive) result[k] = v.asString
            else result[k] = v.toString()
        }
        return result
    }

    private fun findFreePort(): Int {
        ServerSocket(0).use { socket ->
            socket.reuseAddress = true
            return socket.localPort
        }
    }

    private fun bootstrapKernel() {
        val bootstrapScript = """
import sys, os, json, types, builtins

_curr_dir = os.path.abspath(os.getcwd())
for _p in [_curr_dir, os.path.abspath(os.path.join(_curr_dir, "..")), os.path.abspath(os.path.join(_curr_dir, "../.."))]:
    if _p not in sys.path:
        sys.path.insert(0, _p)

__JG_BRIDGE_TOKEN = "${org.jormungandr.core.util.SecurityEscaper.escapePythonString(JupyterIdeActionBridge.BRIDGE_TOKEN)}"
class _JormungandrSdk:
    @staticmethod
    def _trigger(action, **kwargs):
        payload = {"action": action, "bridge_token": __JG_BRIDGE_TOKEN, **kwargs}
        print("__JG_IDE_ACTION__" + json.dumps(payload) + "__JG_IDE_ACTION_END__", flush=True)
        t = kwargs.get("title") or action
        p = kwargs.get("path") or ""
        desc = (" [" + p + "]") if p else ""
        try:
            print("[Jormungandr Studio Trigger] " + t + desc + " -> Studio activated.", flush=True)
        except Exception:
            pass

    @classmethod
    def show_dataframe(cls, data=None, path=None, title="Dataset Explorer", **kwargs):
        if path is not None:
            cls._trigger("show_dataframe", path=os.path.abspath(str(path)), title=title, **kwargs)
            return
        if data is not None:
            if hasattr(data, "to_dict"):
                try:
                    records = data.head(500).to_dict(orient="records")
                    cols = list(data.columns)
                    cls._trigger("show_dataframe", data={"columns": cols, "records": records}, title=title, **kwargs)
                    return
                except Exception:
                    pass
            if isinstance(data, list) and len(data) > 0 and isinstance(data[0], dict):
                cols = list(data[0].keys())
                cls._trigger("show_dataframe", data={"columns": cols, "records": data[:500]}, title=title, **kwargs)
                return
            if isinstance(data, str) and os.path.exists(data):
                cls._trigger("show_dataframe", path=os.path.abspath(data), title=title, **kwargs)
                return
        cls._trigger("show_dataframe", title=title, **kwargs)

    @classmethod
    def show_lakehouse(cls, path=None, **kwargs):
        p = os.path.abspath(str(path)) if path else None
        cls._trigger("show_lakehouse", path=p, **kwargs)

    @classmethod
    def show_pipeline_lineage(cls, path=None, dag_id=None, **kwargs):
        p = os.path.abspath(str(path)) if path and os.path.exists(str(path)) else (path or dag_id)
        cls._trigger("show_pipeline_lineage", path=p, dag_id=dag_id, **kwargs)

    @classmethod
    def show_database_studio(cls, connection=None, dialect=None, query=None, **kwargs):
        conn = connection or dialect
        cls._trigger("show_database_studio", dialect=conn, query=query, **kwargs)

    @classmethod
    def show_model_inspector(cls, path=None, **kwargs):
        p = os.path.abspath(str(path)) if path else None
        cls._trigger("show_model_inspector", path=p, **kwargs)

    @classmethod
    def show_gpu_monitor(cls, **kwargs):
        cls._trigger("show_gpu_monitor", **kwargs)

    @classmethod
    def show_prompt_studio(cls, prompt=None, model=None, system_prompt=None, **kwargs):
        cls._trigger("show_prompt_studio", prompt=prompt, model=model, system_prompt=system_prompt, **kwargs)

    @classmethod
    def show_r_console(cls, **kwargs):
        cls._trigger("show_r_console", **kwargs)

    @classmethod
    def show_plots(cls, **kwargs):
        cls._trigger("show_plots", **kwargs)

    @classmethod
    def show_dag(cls, **kwargs):
        cls._trigger("show_dag", **kwargs)

_jm_mod = types.ModuleType("jormungandr")
for _attr in dir(_JormungandrSdk):
    if not _attr.startswith("_"):
        setattr(_jm_mod, _attr, getattr(_JormungandrSdk, _attr))
setattr(_jm_mod, "_trigger", _JormungandrSdk._trigger)
sys.modules["jormungandr"] = _jm_mod
sys.modules["jm"] = _jm_mod
builtins.jormungandr = _jm_mod
builtins.jm = _jm_mod
""".trimIndent()

        val msgId = UUID.randomUUID().toString()
        val header = JsonObject().apply {
            addProperty("msg_id", msgId)
            addProperty("username", "jormungandr")
            addProperty("session", id)
            addProperty("date", Instant.now().toString())
            addProperty("msg_type", "execute_request")
            addProperty("version", "5.3")
        }
        val content = JsonObject().apply {
            addProperty("code", bootstrapScript)
            addProperty("silent", true)
            addProperty("store_history", false)
            add("user_expressions", JsonObject())
            addProperty("allow_stdin", false)
            addProperty("stop_on_error", false)
        }
        shellSocket?.let { sendMessage(it, header, content) }
    }

    companion object {
        private val DELIMITER = "<IDS|MSG>".toByteArray(StandardCharsets.UTF_8)
    }
}
