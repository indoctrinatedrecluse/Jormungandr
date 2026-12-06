package org.jormungandr.jupyter.kernel

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jormungandr.jupyter.model.JupyterKernelSpec
import java.util.concurrent.ConcurrentHashMap

private val LOG = logger<JupyterKernelService>()

/**
 * Application service managing live Jupyter kernel sessions across all open notebooks.
 */
@Service(Service.Level.APP)
class JupyterKernelService : Disposable {

    private val sessions = ConcurrentHashMap<String, KernelSession>()
    private val sessionLocks = ConcurrentHashMap<String, Mutex>()

    private fun lockFor(notebookKey: String): Mutex =
        sessionLocks.computeIfAbsent(notebookKey) { Mutex() }

    /**
     * Obtains or creates a running kernel session for the given notebook key and kernel specification.
     */
    suspend fun getOrCreateSession(
        notebookKey: String,
        spec: JupyterKernelSpec = KernelDiscovery.discoverKernels().firstOrNull() ?: JupyterKernelSpec("python3", "Python 3", "python", listOf("python", "-m", "ipykernel_launcher", "-f", "{connection_file}")),
        preferZmq: Boolean = true
    ): KernelSession = lockFor(notebookKey).withLock {
        val existing = sessions[notebookKey]
        if (existing != null && existing.status.value.isRunning) {
            return@withLock existing
        }

        var session: KernelSession? = null
        val isPython = spec.language.equals("python", ignoreCase = true)
        val resolvedPythonExe = spec.argv.firstOrNull()
            ?.takeIf { java.io.File(it).isFile }
            ?: KernelDiscovery.findPythonExecutable()

        val shouldUseZmq = if (isPython) {
            preferZmq && KernelDiscovery.hasIpykernel(resolvedPythonExe)
        } else {
            preferZmq && spec.argv.isNotEmpty()
        }

        if (shouldUseZmq) {
            try {
                LOG.info("Attempting ZmqKernelSession for notebook: $notebookKey (lang=${spec.language})")
                val zmq = ZmqKernelSession(spec)
                zmq.start()
                session = zmq
            } catch (e: Exception) {
                LOG.warn("Failed to start ZmqKernelSession, falling back: ${e.message}", e)
            }
        }

        if (session == null) {
            LOG.info("Creating SubprocessPythonSession for notebook: $notebookKey using $resolvedPythonExe")
            val fallback = SubprocessPythonSession(spec, resolvedPythonExe)
            fallback.start()
            session = fallback
        }

        sessions[notebookKey] = session
        session
    }

    /**
     * Retrieves an active session if one exists.
     */
    fun getSession(notebookKey: String): KernelSession? = sessions[notebookKey]

    /**
     * Lists all currently managed kernel sessions.
     */
    fun getActiveSessions(): List<KernelSession> = sessions.values.toList()

    /**
     * Closes and cleans up a specific notebook kernel session.
     */
    suspend fun shutdownSession(notebookKey: String) {
        lockFor(notebookKey).withLock {
            val session = sessions.remove(notebookKey) ?: return@withLock
            LOG.info("Shutting down kernel session for notebook: $notebookKey")
            session.shutdown()
        }
    }

    override fun dispose() {
        LOG.info("Disposing JupyterKernelService: terminating all active kernel sessions...")
        val activeSessions = sessions.values.toList()
        sessions.clear()
        for (session in activeSessions) {
            runCatching {
                if (session is SubprocessPythonSession) {
                    session.forceKill()
                } else {
                    kotlinx.coroutines.runBlocking {
                        kotlinx.coroutines.withTimeoutOrNull(300L) {
                            session.shutdown()
                        }
                    }
                }
            }
        }
    }
}
