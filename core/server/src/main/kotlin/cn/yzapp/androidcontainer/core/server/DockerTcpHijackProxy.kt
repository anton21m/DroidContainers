package cn.yzapp.androidcontainer.core.server

import cn.yzapp.androidcontainer.core.data.AppLogger
import cn.yzapp.androidcontainer.core.data.ContainerRepository
import cn.yzapp.androidcontainer.core.data.DockerWriteState
import cn.yzapp.androidcontainer.core.data.RemoteAuditLog
import cn.yzapp.androidcontainer.core.model.EngineException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Raw TCP front-proxy for the Docker Engine API listener.
 *
 * Ktor 3.6.0 CIO's `expectHttpUpgrade()` strictly requires `HTTP GET` for all `Upgrade`
 * requests, so Docker CLI's `POST /containers/{id}/attach` and `POST /exec/{id}/start`
 * with `Connection: Upgrade` / `Upgrade: tcp` always fail with HTTP 500 inside Ktor CIO.
 *
 * This proxy binds the public Docker port, handles `POST` TCP upgrade requests directly
 * on the raw socket with `HTTP/1.1 101 UPGRADED`, and forwards all other traffic
 * transparently to the internal Ktor CIO server on loopback.
 */
internal class DockerTcpHijackProxy(
    host: String,
    port: Int,
    private val backendPort: Int,
    private val containers: ContainerRepository,
) {
    private val serverSocket = ServerSocket(port, 50, InetAddress.getByName(host))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean(false)

    /** Actual bound TCP port (useful when binding ephemeral port 0 in tests). */
    val localPort: Int get() = serverSocket.localPort

    fun start() {
        scope.launch {
            while (isActive && !closed.get()) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Throwable) {
                    if (closed.get()) break
                    continue
                }
                scope.launch {
                    handleClient(client)
                }
            }
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { serverSocket.close() }
        scope.cancel()
    }

    private suspend fun handleClient(client: Socket) {
        client.use { socket ->
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val headerBytes = readHeaderBlock(input) ?: return
            val parsed = parseRequestHead(headerBytes)
            if (parsed == null) {
                forwardToBackend(socket, headerBytes, input, output)
                return
            }

            val upgradeTarget = matchTcpUpgradeTarget(parsed)
            if (upgradeTarget == null) {
                forwardToBackend(socket, headerBytes, input, output)
                return
            }

            // Preserve CSRF origin guard enforced by RemoteHttpServer.installDockerOriginGuard()
            if (parsed.headers.containsKey("origin")) {
                RemoteAuditLog.record("docker", "denied", "origin header present: ${parsed.method} ${parsed.path}")
                writeJsonError(output, 403, "Forbidden", "origin not allowed")
                return
            }

            when (upgradeTarget) {
                is UpgradeTarget.Attach -> handleAttachUpgrade(parsed, upgradeTarget, input, output)
                is UpgradeTarget.ExecStart -> handleExecStartUpgrade(parsed, upgradeTarget, input, output)
            }
        }
    }

    private suspend fun handleAttachUpgrade(
        req: ParsedRequest,
        target: UpgradeTarget.Attach,
        input: InputStream,
        output: OutputStream,
    ) {
        val entity = containers.resolveForDocker(target.containerRef)
        if (entity == null) {
            writeJsonError(output, 404, "Not Found", "No such container: ${target.containerRef}")
            return
        }
        val contentLength = req.headers["content-length"]?.toIntOrNull() ?: 0
        if (contentLength in 1..MAX_UPGRADE_BODY_BYTES) {
            readExactBytes(input, contentLength)
        }

        val containerId = entity.id
        val attachStdin = req.query["stdin"] == "1" || req.query["stdin"] == "true"
        val tty = DockerWriteState.isTty(containerId)
        val contentType = if (tty) DOCKER_RAW_STREAM_TYPE else DOCKER_MULTIPLEXED_STREAM_TYPE

        writeUpgrade101(output, contentType)

        // Docker CLI calls /attach before /start; break as soon as container starts or fails.
        val startDeadline = System.currentTimeMillis() + ATTACH_START_WAIT_MS
        while (
            !containers.isRunning(containerId) &&
            !DockerWriteState.hasStarted(containerId) &&
            !DockerWriteState.didStartFail(containerId) &&
            System.currentTimeMillis() < startDeadline
        ) {
            delay(100)
        }

        val stdinJob = if (attachStdin) {
            scope.launch {
                forwardStdinLines(input, if (tty) output else null, containerId, tty)
            }
        } else {
            null
        }

        try {
            streamContainerOutput(output, containerId, startOffset = 0L, tty = tty, waitForStdinClose = null)
        } catch (_: Throwable) {
            // Client disconnected or socket closed
        } finally {
            stdinJob?.cancel()
            runCatching { output.flush() }
        }
    }

    private suspend fun handleExecStartUpgrade(
        req: ParsedRequest,
        target: UpgradeTarget.ExecStart,
        input: InputStream,
        output: OutputStream,
    ) {
        val config = ExecRegistry.get(target.execId)
        if (config == null) {
            writeJsonError(output, 404, "Not Found", "No such exec instance: ${target.execId}")
            return
        }
        if (!containers.isRunning(config.containerId)) {
            writeJsonError(output, 409, "Conflict", "Container is not running")
            return
        }

        val contentLength = req.headers["content-length"]?.toIntOrNull() ?: 0
        if (contentLength > MAX_UPGRADE_BODY_BYTES) {
            writeJsonError(output, 413, "Payload Too Large", "request body too large")
            return
        }
        val bodyText = if (contentLength > 0) {
            val bytes = readExactBytes(input, contentLength) ?: return
            String(bytes, Charsets.UTF_8)
        } else {
            ""
        }
        val json = runCatching { Json.parseToJsonElement(bodyText).jsonObject }.getOrNull()
        val detach = json?.boolean("Detach") == true
        val tty = json?.boolean("Tty") ?: config.tty

        if (detach) {
            try {
                containers.exec(config.containerId, config.command)
            } catch (e: EngineException) {
                writeJsonError(output, 409, "Conflict", scrubHostPaths(e.message ?: "exec failed"))
                return
            }
            RemoteAuditLog.record("docker", "exec", "${config.containerId}: ${config.command} (detach)")
            output.write(
                (
                    "HTTP/1.1 200 OK\r\n" +
                        "Api-Version: ${DockerJson.API_VERSION}\r\n" +
                        "OSType: linux\r\n" +
                        "Docker-Experimental: false\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(Charsets.ISO_8859_1),
            )
            output.flush()
            return
        }

        val startOffset = containers.readLogFrom(config.containerId, Long.MAX_VALUE).nextOffset
        try {
            containers.exec(config.containerId, config.command)
        } catch (e: EngineException) {
            writeJsonError(output, 409, "Conflict", scrubHostPaths(e.message ?: "exec failed"))
            return
        }
        RemoteAuditLog.record("docker", "exec", "${config.containerId}: ${config.command}")

        val contentType = if (tty) DOCKER_RAW_STREAM_TYPE else DOCKER_MULTIPLEXED_STREAM_TYPE
        writeUpgrade101(output, contentType)

        val stdinClosed = AtomicBoolean(!config.attachStdin)
        val stdinJob = if (config.attachStdin) {
            scope.launch {
                try {
                    forwardStdinLines(input, if (tty) output else null, config.containerId, tty)
                } finally {
                    stdinClosed.set(true)
                }
            }
        } else {
            null
        }

        try {
            streamContainerOutput(
                output = output,
                containerId = config.containerId,
                startOffset = startOffset,
                tty = tty,
                waitForStdinClose = stdinClosed,
            )
        } catch (_: Throwable) {
            // Client disconnected or socket closed
        } finally {
            stdinJob?.cancel()
            runCatching { output.flush() }
        }
    }

    private suspend fun streamContainerOutput(
        output: OutputStream,
        containerId: String,
        startOffset: Long,
        tty: Boolean,
        waitForStdinClose: AtomicBoolean?,
    ) {
        var offset = startOffset
        var idleRounds = 0
        val deadline = System.currentTimeMillis() + STREAM_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val chunk = containers.readLogFrom(containerId, offset)
            if (chunk.lines.isNotEmpty()) {
                val sep = if (tty) "\r\n" else "\n"
                val payload = chunk.lines.joinToString(sep, postfix = sep).toByteArray(Charsets.UTF_8)
                if (tty) {
                    output.write(payload)
                } else {
                    writeStreamFrame(output, payload)
                }
                output.flush()
                offset = chunk.nextOffset
                idleRounds = 0
            } else {
                idleRounds++
                if (!containers.isRunning(containerId) && idleRounds >= 2) {
                    val finalChunk = containers.readLogFrom(containerId, offset)
                    if (finalChunk.lines.isNotEmpty()) {
                        val sep = if (tty) "\r\n" else "\n"
                        val payload = finalChunk.lines.joinToString(sep, postfix = sep).toByteArray(Charsets.UTF_8)
                        if (tty) {
                            output.write(payload)
                        } else {
                            writeStreamFrame(output, payload)
                        }
                        output.flush()
                    }
                    break
                }
                if (waitForStdinClose?.get() == true && idleRounds >= 3) break
            }
            delay(50)
        }
    }

    private fun forwardStdinLines(
        input: InputStream,
        clientOutput: OutputStream?,
        containerId: String,
        echo: Boolean,
    ) {
        val buf = ByteArray(4096)
        val lineBuf = ByteArrayOutputStream()
        var lastWasCr = false
        try {
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                for (i in 0 until n) {
                    val b = buf[i].toInt() and 0xFF
                    if (b == 0x04) {
                        // Ctrl-D (EOT): exit interactive shell
                        if (containers.isRunning(containerId)) {
                            runCatching { containers.exec(containerId, "exit") }
                        }
                        return
                    }
                    if (b == '\n'.code && lastWasCr) {
                        lastWasCr = false
                        continue
                    }
                    lastWasCr = (b == '\r'.code)
                    if (b == '\n'.code || b == '\r'.code) {
                        if (echo && clientOutput != null) {
                            runCatching {
                                clientOutput.write("\r\n".toByteArray(Charsets.UTF_8))
                                clientOutput.flush()
                            }
                        }
                        val line = String(lineBuf.toByteArray(), Charsets.UTF_8)
                        lineBuf.reset()
                        if (containers.isRunning(containerId)) {
                            runCatching { containers.exec(containerId, line) }
                        }
                    } else if (b == 0x7F || b == 0x08) {
                        // Backspace/DEL in raw TTY mode
                        val bytes = lineBuf.toByteArray()
                        if (bytes.isNotEmpty()) {
                            lineBuf.reset()
                            lineBuf.write(bytes, 0, bytes.size - 1)
                            if (echo && clientOutput != null) {
                                runCatching {
                                    clientOutput.write("\b \b".toByteArray(Charsets.UTF_8))
                                    clientOutput.flush()
                                }
                            }
                        }
                    } else {
                        lineBuf.write(b)
                        if (echo && clientOutput != null) {
                            runCatching {
                                clientOutput.write(b)
                                clientOutput.flush()
                            }
                        }
                        if (echo && lineBuf.size() > 64 * 1024) {
                            lineBuf.reset()
                        }
                    }
                }
            }
            if (lineBuf.size() > 0 && containers.isRunning(containerId)) {
                val trailing = String(lineBuf.toByteArray(), Charsets.UTF_8)
                runCatching { containers.exec(containerId, trailing) }
            }
        } catch (_: Throwable) {
            // Stream closed
        }
    }

    private fun forwardToBackend(
        clientSocket: Socket,
        headerBytes: ByteArray,
        clientIn: InputStream,
        clientOut: OutputStream,
    ) {
        try {
            Socket("127.0.0.1", backendPort).use { backend ->
                backend.tcpNoDelay = true
                val backendIn = backend.getInputStream()
                val backendOut = backend.getOutputStream()
                backendOut.write(headerBytes)
                backendOut.flush()

                val upJob: Job = scope.launch {
                    try {
                        copyStream(clientIn, backendOut)
                    } catch (_: Throwable) {
                    } finally {
                        runCatching { backend.shutdownOutput() }
                    }
                }
                try {
                    copyStream(backendIn, clientOut)
                } catch (_: Throwable) {
                } finally {
                    runCatching { clientSocket.shutdownOutput() }
                    upJob.cancel()
                }
            }
        } catch (e: Throwable) {
            AppLogger.w(TAG, "proxy forward failed: ${e.message}")
        }
    }

    private fun copyStream(from: InputStream, to: OutputStream) {
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = from.read(buf)
            if (n <= 0) break
            to.write(buf, 0, n)
            to.flush()
        }
    }

    private fun writeUpgrade101(output: OutputStream, contentType: String) {
        val response = buildString {
            append("HTTP/1.1 101 UPGRADED\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Connection: Upgrade\r\n")
            append("Upgrade: tcp\r\n")
            append("Api-Version: ").append(DockerJson.API_VERSION).append("\r\n")
            append("OSType: linux\r\n")
            append("Docker-Experimental: false\r\n")
            append("\r\n")
        }
        output.write(response.toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun writeJsonError(output: OutputStream, code: Int, reason: String, message: String) {
        val body = """{"message":${JsonPrimitive(message)}}""".toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: application/json\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Api-Version: ").append(DockerJson.API_VERSION).append("\r\n")
            append("OSType: linux\r\n")
            append("Docker-Experimental: false\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }.toByteArray(Charsets.ISO_8859_1)
        output.write(header)
        output.write(body)
        output.flush()
    }

    private fun writeStreamFrame(output: OutputStream, payload: ByteArray) {
        val header = ByteArray(8)
        header[0] = 1 // stdout
        val len = payload.size
        header[4] = (len ushr 24).toByte()
        header[5] = (len ushr 16).toByte()
        header[6] = (len ushr 8).toByte()
        header[7] = len.toByte()
        output.write(header)
        output.write(payload)
    }

    /** Read bytes up to and including `\r\n\r\n` (capped at [MAX_HEADER_BYTES]). */
    private fun readHeaderBlock(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream(512)
        var state = 0
        while (out.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toByteArray()
            out.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) return out.toByteArray() else if (b == '\r'.code) 1 else 0
                else -> 0
            }
        }
        return out.toByteArray()
    }

    private fun readExactBytes(input: InputStream, count: Int): ByteArray? {
        val data = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(data, offset, count - offset)
            if (n < 0) return null
            offset += n
        }
        return data
    }

    private sealed interface UpgradeTarget {
        data class Attach(val containerRef: String) : UpgradeTarget
        data class ExecStart(val execId: String) : UpgradeTarget
    }

    private data class ParsedRequest(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
    )

    private fun parseRequestHead(bytes: ByteArray): ParsedRequest? {
        val text = String(bytes, Charsets.ISO_8859_1)
        val lines = text.split("\r\n")
        val requestLine = lines.firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val rawTarget = parts[1]
        val path = rawTarget.substringBefore('?')
        val queryRaw = rawTarget.substringAfter('?', "")
        val query = if (queryRaw.isEmpty()) {
            emptyMap()
        } else {
            queryRaw.split('&').mapNotNull { pair ->
                val idx = pair.indexOf('=')
                if (idx <= 0) {
                    null
                } else {
                    val k = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrDefault(pair.substring(0, idx))
                    val v = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrDefault(pair.substring(idx + 1))
                    k to v
                }
            }.toMap()
        }
        val headers = mutableMapOf<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
        }
        return ParsedRequest(method, path, query, headers)
    }

    private fun matchTcpUpgradeTarget(req: ParsedRequest): UpgradeTarget? {
        if (req.method != "POST") return null
        if (!req.headers["upgrade"].equals("tcp", ignoreCase = true)) return null
        ATTACH_PATH.matchEntire(req.path)?.let {
            return UpgradeTarget.Attach(it.groupValues[1])
        }
        EXEC_START_PATH.matchEntire(req.path)?.let {
            return UpgradeTarget.ExecStart(it.groupValues[1])
        }
        return null
    }

    private fun JsonObject.boolean(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.content?.toBooleanStrictOrNull()

    private companion object {
        const val TAG = "DockerHijack"
        const val MAX_HEADER_BYTES = 64 * 1024
        const val MAX_UPGRADE_BODY_BYTES = 64 * 1024
        const val ATTACH_START_WAIT_MS = 15_000L
        const val STREAM_TIMEOUT_MS = 30 * 60 * 1000L
        const val DOCKER_MULTIPLEXED_STREAM_TYPE = "application/vnd.docker.multiplexed-stream"
        const val DOCKER_RAW_STREAM_TYPE = "application/vnd.docker.raw-stream"

        val ATTACH_PATH = Regex("^(?:/v[^/]+)?/containers/([^/]+)/attach$")
        val EXEC_START_PATH = Regex("^(?:/v[^/]+)?/exec/([^/]+)/start$")
    }
}
