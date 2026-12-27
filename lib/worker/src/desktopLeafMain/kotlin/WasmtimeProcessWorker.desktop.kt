package dev.brahmkshatriya.wasmtime.worker

import dev.brahmkshatriya.wasmtime.WasmtimeExtensionException
import dev.brahmkshatriya.wasmtime.WasmtimeExtensionLogEvent
import dev.brahmkshatriya.wasmtime.WasmtimeExtensionLogger
import dev.brahmkshatriya.wasmtime.WasmtimeExtensionManifest
import dev.brahmkshatriya.wasmtime.WasmtimeExtensionStorage
import dev.brahmkshatriya.wasmtime.WasmtimeExtensionTransport
import dev.brahmkshatriya.wasmtime.WasmtimeHostServiceDispatcher
import dev.brahmkshatriya.wasmtime.WasmtimeHostServices
import dev.brahmkshatriya.wasmtime.WasmtimeLimits
import dev.brahmkshatriya.wasmtime.WasmtimeLoadedExtension
import dev.brahmkshatriya.wasmtime.WasmtimePermissionDeniedException
import dev.brahmkshatriya.wasmtime.WasmtimeRuntime
import dev.brahmkshatriya.wasmtime.WasmtimeTimeoutException
import dev.brahmkshatriya.wasmtime.loadWasmtimeExtensionWithTransport
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_ipc_conn_close
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_ipc_conn_shutdown
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_ipc_conn_t
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_ipc_recv_frame
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_ipc_send_frame
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_ipc_server_accept
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_ipc_server_close
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_ipc_server_create
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_ipc_server_t
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_proc_current_pid
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_proc_is_alive
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_proc_spawn
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_proc_terminate
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_random_hex
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_worker_default_cache_dir
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_worker_file_readable
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_worker_free
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_worker_materialize
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_worker_mkdirs
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_worker_sibling_path
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_worker_supports_zygote
import dev.brahmkshatriya.wasmtime.worker.cinterop.wasmtime_kmp_worker_write_file_atomic
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import platform.posix.size_tVar

private val WORKER_CONNECT_TIMEOUT = 15.seconds
private val ZYGOTE_CONNECT_TIMEOUT = 90.seconds
private val WORKER_INIT_TIMEOUT = 90.seconds
private val WORKER_SHUTDOWN_TIMEOUT = 1_500.milliseconds
private val WORKER_KILL_GRACE_PERIOD = 300.milliseconds
private const val PATH_BUFFER_BYTES = 4096
private const val ERR_BUFFER_BYTES = 512

internal actual fun createPlatformWasmtimeWorkerPool(
    config: WasmtimeWorkerConfig,
): PlatformWasmtimeWorkerPool = DesktopNativeWasmtimeWorkerPool(config)

@OptIn(ExperimentalForeignApi::class)
private class DesktopNativeWasmtimeWorkerPool(
    private val config: WasmtimeWorkerConfig,
) : PlatformWasmtimeWorkerPool {
    private val workerExeMutex = Mutex()
    private val runtimeCacheMutex = Mutex()
    private val zygoteMutex = Mutex()
    private var resolvedWorkerExe: String? = null
    private val zygotes = mutableMapOf<String, DesktopWasmZygoteConnection>()
    private val unavailableZygoteDirs = mutableSetOf<String>()

    override val isSupported: Boolean = true

    override suspend fun <T> tryLoadExtension(
        wasm: ByteArray,
        extensionId: String,
        extensionName: String,
        runtime: WasmtimeRuntime?,
        manifest: WasmtimeExtensionManifest?,
        services: WasmtimeHostServices,
        limits: WasmtimeLimits,
        maxArgumentBytes: Int,
        maxResultBytes: Int,
        proxyFactory: (WasmtimeExtensionTransport) -> T,
    ): WasmtimeLoadedExtension<T>? {
        val workerExe = resolveWorkerExecutable() ?: return null
        val runtimeDir = resolveRuntimeDirectory(runtime)
        val serverHandle = createLoopbackServer() ?: return null
        val token = generateWorkerAuthToken() ?: run {
            wasmtime_kmp_ipc_server_close(serverHandle.server)
            return null
        }

        val childPid = spawnWorkerProcess(
            workerExe = workerExe,
            runtimeDir = runtimeDir,
            port = serverHandle.port,
            token = token,
            extensionName = extensionName,
            extensionId = extensionId,
        )
        if (childPid <= 0L) {
            wasmtime_kmp_ipc_server_close(serverHandle.server)
            return null
        }

        val conn = try {
            acceptAuthenticatedConnection(serverHandle.server, token, WORKER_CONNECT_TIMEOUT)
        } finally {
            wasmtime_kmp_ipc_server_close(serverHandle.server)
        } ?: run {
            wasmtime_kmp_proc_terminate(childPid, force = 1)
            return null
        }

        val hasHttpServices = hasAnyHostService(services)
        val dispatcher = if (hasHttpServices) {
            services.createServiceDispatcher(extensionId.ifBlank { manifest?.id })
        } else {
            null
        }
        val transport = ProcessWasmtimeExtensionTransport(
            extensionName = extensionName.ifBlank { "wasm" },
            childPid = childPid,
            conn = conn,
            serviceDispatcher = dispatcher,
            maxArgumentBytes = maxArgumentBytes,
        )
        return try {
            transport.initialize(
                limits = limits,
                maxResultBytes = maxResultBytes,
                hasHttpServices = hasHttpServices,
                storage = services.storage,
                wasmBytes = wasm,
            )
            loadWasmtimeExtensionWithTransport(
                transport = transport,
                manifest = manifest,
                logger = services.logger ?: config.logger,
                closeHostServices = { transport.shutdownGracefully() },
                proxyFactory = proxyFactory,
            )
        } catch (ce: CancellationException) {
            withContext(NonCancellable) { transport.shutdownGracefully() }
            throw ce
        } catch (failure: Throwable) {
            withContext(NonCancellable) { transport.shutdownGracefully() }
            throw failure
        }
    }

    override fun close() {
        val active = zygotes.values.toList()
        zygotes.clear()
        active.forEach { it.close() }
    }

    private suspend fun resolveWorkerExecutable(): String? = workerExeMutex.withLock {
        resolvedWorkerExe?.let { return@withLock it }
        val resolved = withContext(Dispatchers.IO) { resolveWorkerExecutableBlocking() }
        if (resolved != null) resolvedWorkerExe = resolved
        resolved
    }

    private fun resolveWorkerExecutableBlocking(): String? {
        config.workerExecutablePath?.trim()?.takeIf { it.isNotEmpty() }?.let { explicit ->
            if (wasmtime_kmp_worker_file_readable(explicit) != 0) return explicit
        }
        config.siblingWorkerName?.trim()?.takeIf { it.isNotEmpty() }?.let { sibling ->
            findSiblingWorker(sibling)?.let { return it }
        }
        return materializeEmbeddedWorker(config.cacheDirectory)
    }

    private suspend fun resolveRuntimeDirectory(runtime: WasmtimeRuntime?): String? {
        config.runtimeDirectory?.trim()?.takeIf { it.isNotEmpty() }?.let { configured ->
            if (wasmtime_kmp_worker_file_readable("$configured/runtime.tsv") != 0) {
                return configured
            }
        }
        if (runtime == null) return null
        return runtimeCacheMutex.withLock {
            withContext(Dispatchers.IO) { materializeRuntimeDirectoryBlocking(runtime) }
        }
    }

    private fun materializeRuntimeDirectoryBlocking(runtime: WasmtimeRuntime): String? {
        val baseCache = config.cacheDirectory?.trim()?.takeIf { it.isNotEmpty() }
            ?: resolveDefaultCacheDir()
            ?: return null
        val hash = computeRuntimeFingerprint(runtime)
        val dir = "$baseCache/runtime-$hash"
        val tsvPath = "$dir/runtime.tsv"
        if (wasmtime_kmp_worker_file_readable(tsvPath) != 0) return dir
        if (wasmtime_kmp_worker_mkdirs(dir) == 0) return null

        val manifest = StringBuilder()
        runtime.modules.forEachIndexed { index, module ->
            val fileName = "mod_$index.wasm"
            if (!writeFileAtomicBlocking("$dir/$fileName", module.wasm)) {
                return null
            }
            manifest.append(module.name).append('\t').append(fileName).append('\n')
        }
        val tsvBytes = manifest.toString().encodeToByteArray()
        if (!writeFileAtomicBlocking(tsvPath, tsvBytes)) {
            return null
        }
        return dir
    }

    private suspend fun spawnWorkerProcess(
        workerExe: String,
        runtimeDir: String?,
        port: Int,
        token: String,
        extensionName: String,
        extensionId: String,
    ): Long {
        if (config.useZygote &&
            !runtimeDir.isNullOrBlank() &&
            wasmtime_kmp_worker_supports_zygote() != 0
        ) {
            val zygotePid = trySpawnViaZygote(
                workerExe = workerExe,
                runtimeDir = runtimeDir,
                workerPort = port,
                workerToken = token,
                extensionName = extensionName,
                extensionId = extensionId,
            )
            if (zygotePid > 0L) return zygotePid
        }

        val displayName = formatDisplayName(config.processNamePrefix, extensionName, extensionId)
        val args = buildList {
            add("--wasm-worker")
            add("--port"); add(port.toString())
            add("--token"); add(token)
            add("--parent-pid"); add(wasmtime_kmp_proc_current_pid().toString())
            add("--name"); add(extensionName)
            add("--id"); add(extensionId)
            add("--process-prefix"); add(config.processNamePrefix)
            if (!runtimeDir.isNullOrBlank()) {
                add("--runtime-dir"); add(runtimeDir)
            }
        }
        return withContext(Dispatchers.IO) {
            spawnNativeProcess(workerExe, displayName, args)
        }
    }

    private suspend fun trySpawnViaZygote(
        workerExe: String,
        runtimeDir: String,
        workerPort: Int,
        workerToken: String,
        extensionName: String,
        extensionId: String,
    ): Long = zygoteMutex.withLock {
        if (runtimeDir in unavailableZygoteDirs) return@withLock -1L
        val existing = zygotes[runtimeDir]?.takeIf { it.isAlive() }
        val conn = existing ?: startZygoteConnection(workerExe, runtimeDir)?.also {
            zygotes[runtimeDir] = it
        } ?: run {
            unavailableZygoteDirs += runtimeDir
            return@withLock -1L
        }
        val pid = conn.spawnWorker(workerPort, workerToken, extensionName, extensionId)
        if (pid > 0L) return@withLock pid
        conn.close()
        zygotes.remove(runtimeDir)
        -1L
    }

    private suspend fun startZygoteConnection(
        workerExe: String,
        runtimeDir: String,
    ): DesktopWasmZygoteConnection? {
        val serverHandle = createLoopbackServer() ?: return null
        val token = generateWorkerAuthToken() ?: run {
            wasmtime_kmp_ipc_server_close(serverHandle.server)
            return null
        }
        val args = listOf(
            "--zygote",
            "--port", serverHandle.port.toString(),
            "--token", token,
            "--parent-pid", wasmtime_kmp_proc_current_pid().toString(),
            "--runtime-dir", runtimeDir,
            "--process-prefix", config.processNamePrefix,
            "--zygote-name", config.zygoteProcessName,
        )
        val zygotePid = withContext(Dispatchers.IO) {
            spawnNativeProcess(workerExe, config.zygoteProcessName, args)
        }
        if (zygotePid <= 0L) {
            wasmtime_kmp_ipc_server_close(serverHandle.server)
            return null
        }
        val conn = try {
            acceptAuthenticatedConnection(serverHandle.server, token, ZYGOTE_CONNECT_TIMEOUT)
        } finally {
            wasmtime_kmp_ipc_server_close(serverHandle.server)
        }
        if (conn == null) {
            wasmtime_kmp_proc_terminate(zygotePid, force = 1)
            return null
        }
        return DesktopWasmZygoteConnection(zygotePid = zygotePid, conn = conn, logger = config.logger)
    }

    private fun materializeEmbeddedWorker(cacheDir: String?): String? = memScoped {
        val outBuf = allocArray<ByteVar>(PATH_BUFFER_BYTES)
        val errBuf = allocArray<ByteVar>(ERR_BUFFER_BYTES)
        val ok = wasmtime_kmp_worker_materialize(
            cache_dir_override = cacheDir,
            out_path = outBuf,
            out_cap = PATH_BUFFER_BYTES.convert(),
            err_buf = errBuf,
            err_cap = ERR_BUFFER_BYTES.convert(),
        )
        if (ok != 0) {
            outBuf.toKString()
        } else {
            config.logger?.log(
                WasmtimeExtensionLogEvent(
                    extensionId = null,
                    level = WasmtimeExtensionLogEvent.Level.Warning,
                    message = "Failed to extract embedded worker: ${errBuf.toKString()}",
                ),
            )
            null
        }
    }
}

@OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)
private class DesktopWasmZygoteConnection(
    private val zygotePid: Long,
    private val conn: CPointer<wasmtime_kmp_ipc_conn_t>,
    private val logger: WasmtimeExtensionLogger?,
) {
    private val nextRequestId = AtomicInt(1)
    private val closed = AtomicInt(0)

    fun isAlive(): Boolean = closed.load() == 0 && wasmtime_kmp_proc_is_alive(zygotePid) != 0

    suspend fun spawnWorker(
        workerPort: Int,
        workerToken: String,
        extensionName: String,
        extensionId: String,
    ): Long {
        val reqId = nextRequestId.addAndFetch(1)
        val payload = encodeZygoteSpawn(workerPort, workerToken, extensionName, extensionId)
        val reply = withContext(Dispatchers.IO) {
            if (!sendFrameBlocking(conn, WORKER_FRAME_ZYGOTE_SPAWN, reqId, payload)) {
                return@withContext null
            }
            receiveFrameBlocking(conn, WORKER_CONNECT_TIMEOUT.inWholeMilliseconds.toInt())
        } ?: return -1L

        return when (reply.type) {
            WORKER_FRAME_ZYGOTE_SPAWN_OK -> if (reply.requestId == reqId) {
                decodeZygoteSpawnOk(reply.payload)
            } else {
                -1L
            }
            WORKER_FRAME_ZYGOTE_SPAWN_ERROR -> {
                logger?.log(
                    WasmtimeExtensionLogEvent(
                        extensionId = extensionId.ifBlank { null },
                        level = WasmtimeExtensionLogEvent.Level.Warning,
                        message = "Zygote spawn failed: ${reply.payload.decodeToString()}",
                    ),
                )
                -1L
            }
            else -> -1L
        }
    }

    fun close() {
        if (!closed.compareAndSet(0, 1)) return
        wasmtime_kmp_ipc_conn_close(conn)
        if (wasmtime_kmp_proc_is_alive(zygotePid) != 0) {
            wasmtime_kmp_proc_terminate(zygotePid, force = 0)
        }
    }
}

@OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)
private class ProcessWasmtimeExtensionTransport(
    private val extensionName: String,
    private val childPid: Long,
    private val conn: CPointer<wasmtime_kmp_ipc_conn_t>,
    private val serviceDispatcher: WasmtimeHostServiceDispatcher?,
    private val maxArgumentBytes: Int,
) : WasmtimeExtensionTransport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val nextRequestId = AtomicInt(1)
    private val pendingLock = Mutex()
    private val pendingInvokes = mutableMapOf<Int, CompletableDeferred<ByteArray>>()
    private val initDeferred = CompletableDeferred<Unit>()
    private val shutdownDeferred = CompletableDeferred<Unit>()
    private val deadlineControlChannel = Channel<Byte>(Channel.UNLIMITED)
    private val closed = AtomicInt(0)
    private val connClosed = AtomicInt(0)

    override val supportsPersistentResources: Boolean = true

    init {
        scope.launch(Dispatchers.IO) { readLoop() }
        scope.launch(Dispatchers.IO) { pumpDeadlineControlFrames() }
    }

    suspend fun initialize(
        limits: WasmtimeLimits,
        maxResultBytes: Int,
        hasHttpServices: Boolean,
        storage: WasmtimeExtensionStorage?,
        wasmBytes: ByteArray,
    ) {
        val reqId = nextRequestId.addAndFetch(1)
        val payload = encodeWorkerInit(limits, maxResultBytes, hasHttpServices, storage, wasmBytes)
        val sent = withContext(Dispatchers.IO) {
            sendFrameBlocking(conn, WORKER_FRAME_INIT, reqId, payload)
        }
        check(sent) { "Failed to send INIT frame to Wasmtime worker '$extensionName'" }
        val ok = withTimeoutOrNull(WORKER_INIT_TIMEOUT) {
            initDeferred.await()
            true
        }
        check(ok == true) { "Timed out initializing Wasmtime worker '$extensionName'" }
    }

    override suspend fun invoke(methodId: Int, arguments: ByteArray): ByteArray {
        check(closed.load() == 0) { "Wasmtime worker '$extensionName' is closed" }
        require(maxArgumentBytes == 0 || arguments.size <= maxArgumentBytes) {
            "extension arguments exceed maxArgumentBytes: ${arguments.size} > $maxArgumentBytes"
        }
        val reqId = nextRequestId.addAndFetch(1)
        val deferred = CompletableDeferred<ByteArray>()
        pendingLock.withLock { pendingInvokes[reqId] = deferred }
        return try {
            val sent = withContext(Dispatchers.IO) {
                sendFrameBlocking(conn, WORKER_FRAME_GUEST_INVOKE, reqId, encodeGuestInvoke(methodId, arguments))
            }
            check(sent) { "Wasmtime worker '$extensionName' disconnected while sending invoke" }
            deferred.await()
        } catch (ce: CancellationException) {
            pendingLock.withLock { pendingInvokes.remove(reqId) }
            throw ce
        }
    }

    override fun pauseExecutionDeadline(): AutoCloseable {
        if (closed.load() != 0) return AutoCloseable {}
        deadlineControlChannel.trySend(WORKER_FRAME_DEADLINE_PAUSE)
        val released = AtomicInt(0)
        return AutoCloseable {
            if (!released.compareAndSet(0, 1)) return@AutoCloseable
            if (closed.load() != 0) return@AutoCloseable
            deadlineControlChannel.trySend(WORKER_FRAME_DEADLINE_RESUME)
        }
    }

    suspend fun shutdownGracefully() {
        if (!closed.compareAndSet(0, 1)) return
        withContext(NonCancellable) {
            try {
                withTimeoutOrNull(WORKER_SHUTDOWN_TIMEOUT) {
                    val sent = withContext(Dispatchers.IO) {
                        sendFrameBlocking(conn, WORKER_FRAME_SHUTDOWN, nextRequestId.addAndFetch(1), ByteArray(0))
                    }
                    if (sent) shutdownDeferred.await()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
            } finally {
                try {
                    serviceDispatcher?.closeAsync()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                }
                teardownConnectionAndProcess()
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(0, 1)) return
        deadlineControlChannel.close()
        try {
            serviceDispatcher?.close()
        } catch (_: Throwable) {
        }
        scope.cancel()
        closeConnOnce()
        if (wasmtime_kmp_proc_is_alive(childPid) != 0) {
            wasmtime_kmp_proc_terminate(childPid, force = 0)
        }
    }

    private suspend fun pumpDeadlineControlFrames() {
        for (frameType in deadlineControlChannel) {
            if (closed.load() != 0) break
            sendFrameBlocking(conn, frameType, nextRequestId.addAndFetch(1), ByteArray(0))
        }
    }

    private suspend fun teardownConnectionAndProcess() {
        deadlineControlChannel.close()
        failAllPending(IllegalStateException("Wasmtime worker '$extensionName' shut down"))
        wasmtime_kmp_ipc_conn_shutdown(conn)
        scope.cancel()
        closeConnOnce()
        if (wasmtime_kmp_proc_is_alive(childPid) == 0) return
        wasmtime_kmp_proc_terminate(childPid, force = 0)
        delay(WORKER_KILL_GRACE_PERIOD)
        if (wasmtime_kmp_proc_is_alive(childPid) != 0) {
            wasmtime_kmp_proc_terminate(childPid, force = 1)
        }
    }

    private fun closeConnOnce() {
        if (connClosed.compareAndSet(0, 1)) {
            wasmtime_kmp_ipc_conn_close(conn)
        }
    }

    private suspend fun readLoop() {
        try {
            while (true) {
                val frame = receiveFrameBlocking(conn, timeoutMs = -1) ?: break
                handleIncomingFrame(frame)
            }
        } catch (_: CancellationException) {
        } catch (failure: Throwable) {
            failAllPending(failure)
            return
        }
        failAllPending(IllegalStateException("Wasmtime worker '$extensionName' disconnected"))
    }

    private suspend fun handleIncomingFrame(frame: WorkerFrame) {
        when (frame.type) {
            WORKER_FRAME_INIT_OK -> initDeferred.complete(Unit)
            WORKER_FRAME_INIT_ERROR -> {
                val message = frame.payload.decodeToString().ifBlank { "Worker initialization failed" }
                initDeferred.completeExceptionally(IllegalStateException(message))
            }
            WORKER_FRAME_GUEST_INVOKE_OK -> {
                val deferred = pendingLock.withLock { pendingInvokes.remove(frame.requestId) }
                deferred?.complete(frame.payload)
            }
            WORKER_FRAME_GUEST_INVOKE_ERROR -> {
                val err = decodeGuestInvokeError(frame.payload)
                val deferred = pendingLock.withLock { pendingInvokes.remove(frame.requestId) }
                val exception: Throwable = if (err.remoteType == "WasmtimeTimeoutException") {
                    WasmtimeTimeoutException(err.message)
                } else {
                    WasmtimeExtensionException(err.remoteType, err.message, err.stackTrace)
                }
                deferred?.completeExceptionally(exception)
            }
            WORKER_FRAME_HOST_HTTP -> {
                scope.launch { dispatchHostHttp(frame.requestId, frame.payload) }
            }
            WORKER_FRAME_SHUTDOWN_OK -> shutdownDeferred.complete(Unit)
        }
    }

    private suspend fun dispatchHostHttp(requestId: Int, payload: ByteArray) {
        val dispatcher = serviceDispatcher ?: run {
            sendHostHttpErrorQuietly(requestId, HOST_ERROR_PERMISSION_DENIED, "Host HTTP services are disabled")
            return
        }
        try {
            val request = decodeHostHttpRequest(payload)
            val response = dispatcher.execute(request)
            withContext(Dispatchers.IO) {
                sendFrameBlocking(conn, WORKER_FRAME_HOST_HTTP_OK, requestId, encodeHostHttpResponse(response))
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (denied: WasmtimePermissionDeniedException) {
            sendHostHttpErrorQuietly(requestId, HOST_ERROR_PERMISSION_DENIED, denied.message)
        } catch (timeout: WasmtimeTimeoutException) {
            sendHostHttpErrorQuietly(requestId, HOST_ERROR_TIMEOUT, timeout.message)
        } catch (failure: Throwable) {
            sendHostHttpErrorQuietly(requestId, HOST_ERROR_GENERIC, failure.message ?: failure::class.simpleName)
        }
    }

    private suspend fun sendHostHttpErrorQuietly(requestId: Int, kind: Byte, message: String?) {
        withContext(Dispatchers.IO) {
            sendFrameBlocking(conn, WORKER_FRAME_HOST_HTTP_ERROR, requestId, encodeHostHttpError(kind, message.orEmpty()))
        }
    }

    private suspend fun failAllPending(cause: Throwable) {
        if (!initDeferred.isCompleted) {
            initDeferred.completeExceptionally(cause)
        }
        if (!shutdownDeferred.isCompleted) {
            shutdownDeferred.complete(Unit)
        }
        val drained = pendingLock.withLock {
            val copy = pendingInvokes.values.toList()
            pendingInvokes.clear()
            copy
        }
        drained.forEach { it.completeExceptionally(cause) }
    }
}

@OptIn(ExperimentalForeignApi::class)
private class LoopbackServerHandle(
    val server: CPointer<wasmtime_kmp_ipc_server_t>,
    val port: Int,
)

@OptIn(ExperimentalForeignApi::class)
private fun createLoopbackServer(): LoopbackServerHandle? = memScoped {
    val portOut = alloc<IntVar>()
    val server = wasmtime_kmp_ipc_server_create(portOut.ptr) ?: return null
    val port = portOut.value
    if (port <= 0) {
        wasmtime_kmp_ipc_server_close(server)
        return null
    }
    LoopbackServerHandle(server = server, port = port)
}

@OptIn(ExperimentalForeignApi::class)
private suspend fun acceptAuthenticatedConnection(
    server: CPointer<wasmtime_kmp_ipc_server_t>,
    expectedToken: String,
    timeout: Duration,
): CPointer<wasmtime_kmp_ipc_conn_t>? = withContext(Dispatchers.IO) {
    val totalMs = timeout.inWholeMilliseconds.coerceAtLeast(1_000L)
    var remainingMs = totalMs
    while (remainingMs > 0L) {
        val slice = remainingMs.coerceAtMost(2_000L).toInt()
        val conn = wasmtime_kmp_ipc_server_accept(server, slice)
        if (conn == null) {
            remainingMs -= slice
            continue
        }
        val auth = receiveFrameBlocking(conn, timeoutMs = 3_000)
        if (auth != null &&
            auth.type == WORKER_FRAME_AUTH &&
            auth.payload.decodeToString() == expectedToken
        ) {
            return@withContext conn
        }
        wasmtime_kmp_ipc_conn_close(conn)
        remainingMs -= slice
    }
    null
}

@OptIn(ExperimentalForeignApi::class)
private fun sendFrameBlocking(
    conn: CPointer<wasmtime_kmp_ipc_conn_t>,
    frameType: Byte,
    requestId: Int,
    payload: ByteArray,
): Boolean {
    if (payload.isEmpty()) {
        return wasmtime_kmp_ipc_send_frame(
            conn = conn,
            frame_type = frameType.toUByte(),
            req_id = requestId,
            payload = null,
            payload_len = 0u,
        ) != 0
    }
    return payload.usePinned { pinned ->
        wasmtime_kmp_ipc_send_frame(
            conn = conn,
            frame_type = frameType.toUByte(),
            req_id = requestId,
            payload = pinned.addressOf(0).reinterpret(),
            payload_len = payload.size.convert(),
        ) != 0
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun receiveFrameBlocking(
    conn: CPointer<wasmtime_kmp_ipc_conn_t>,
    timeoutMs: Int,
): WorkerFrame? = memScoped {
    val typeOut = alloc<UByteVar>()
    val reqIdOut = alloc<IntVar>()
    val payloadOut = alloc<CPointerVar<UByteVar>>()
    val lenOut = alloc<size_tVar>()
    val rc = wasmtime_kmp_ipc_recv_frame(
        conn = conn,
        timeout_ms = timeoutMs,
        type_out = typeOut.ptr,
        req_id_out = reqIdOut.ptr,
        payload_out = payloadOut.ptr,
        len_out = lenOut.ptr,
    )
    if (rc <= 0) return null
    val ptr = payloadOut.value
    val length = lenOut.value.toInt()
    val bytes = try {
        if (ptr != null && length > 0) {
            ptr.reinterpret<ByteVar>().readBytes(length)
        } else {
            ByteArray(0)
        }
    } finally {
        if (ptr != null) wasmtime_kmp_worker_free(ptr)
    }
    WorkerFrame(
        type = typeOut.value.toByte(),
        requestId = reqIdOut.value,
        payload = bytes,
    )
}

@OptIn(ExperimentalForeignApi::class)
private fun spawnNativeProcess(
    exePath: String,
    displayName: String,
    args: List<String>,
): Long = memScoped {
    val cArgs = allocArray<CPointerVar<ByteVar>>(args.size)
    args.forEachIndexed { index, arg ->
        cArgs[index] = arg.cstr.getPointer(this)
    }
    wasmtime_kmp_proc_spawn(
        exe_path = exePath,
        display_argv0 = displayName,
        args = cArgs,
        arg_count = args.size,
    )
}

@OptIn(ExperimentalForeignApi::class)
private fun generateWorkerAuthToken(): String? = memScoped {
    val byteCount = 16
    val buf = allocArray<ByteVar>(byteCount * 2 + 1)
    if (wasmtime_kmp_random_hex(buf, byteCount.convert()) == 0) return null
    buf.toKString()
}

@OptIn(ExperimentalForeignApi::class)
private fun resolveDefaultCacheDir(): String? = memScoped {
    val buf = allocArray<ByteVar>(PATH_BUFFER_BYTES)
    if (wasmtime_kmp_worker_default_cache_dir(buf, PATH_BUFFER_BYTES.convert()) == 0) return null
    buf.toKString()
}

@OptIn(ExperimentalForeignApi::class)
private fun findSiblingWorker(siblingName: String): String? = memScoped {
    val buf = allocArray<ByteVar>(PATH_BUFFER_BYTES)
    if (wasmtime_kmp_worker_sibling_path(siblingName, buf, PATH_BUFFER_BYTES.convert()) == 0) return null
    buf.toKString()
}

@OptIn(ExperimentalForeignApi::class)
private fun writeFileAtomicBlocking(
    path: String,
    data: ByteArray,
): Boolean {
    if (data.isEmpty()) {
        return wasmtime_kmp_worker_write_file_atomic(path, null, 0u, 0) != 0
    }
    return data.usePinned { pinned ->
        wasmtime_kmp_worker_write_file_atomic(
            path = path,
            data = pinned.addressOf(0).reinterpret(),
            len = data.size.convert(),
            executable = 0,
        ) != 0
    }
}

private fun hasAnyHostService(services: WasmtimeHostServices): Boolean =
    services.http != null ||
        services.webSocket != null ||
        services.sockets != null ||
        services.resources != null ||
        services.remoteResources != null ||
        services.logger != null

private fun formatDisplayName(prefix: String, extensionName: String, extensionId: String): String {
    val raw = extensionName.trim().ifEmpty { extensionId.trim() }.ifEmpty { "wasm" }
    val normalized = raw.replace(Regex("\\s+"), " ")
    return "$prefix$normalized"
}

private fun computeRuntimeFingerprint(runtime: WasmtimeRuntime): String {
    var h1 = -3750763034362895579L // FNV-1a 64-bit offset basis
    var h2 = 0x517cc1b727220a95L
    val modules = runtime.modules
    for (i in modules.indices) {
        val nameBytes = modules[i].name.encodeToByteArray()
        for (b in nameBytes) {
            h1 = (h1 xor (b.toLong() and 0xFFL)) * 1099511628211L
            h2 = ((h2 shl 5) or (h2 ushr 59)) xor (b.toLong() and 0xFFL)
        }
        val wasmBytes = modules[i].wasm
        h1 = (h1 xor wasmBytes.size.toLong()) * 1099511628211L
        for (b in wasmBytes) {
            h1 = (h1 xor (b.toLong() and 0xFFL)) * 1099511628211L
            h2 = ((h2 shl 7) or (h2 ushr 57)) xor ((b.toLong() and 0xFFL) * 0x9e3779b97f4a7c15uL.toLong())
        }
    }
    return "${h1.toULong().toString(16).padStart(16, '0')}${h2.toULong().toString(16).padStart(16, '0')}"
}
