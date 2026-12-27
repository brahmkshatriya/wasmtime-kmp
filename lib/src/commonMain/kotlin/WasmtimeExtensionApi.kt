package dev.brahmkshatriya.wasmtime

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

const val WASMTIME_EXTENSION_API_VERSION: Int = 2

/** Capabilities declared by an extension bundle. They describe requirements; the host still chooses what to grant. */
enum class WasmtimeExtensionCapability {
    Http,
    WebSockets,
    Tcp,
    Udp,
    PersistentStorage,
    CacheStorage,
    TemporaryStorage,
    Credentials,
    Logging,
    Streaming,
    HostResources,
}

/** Build-time metadata packaged next to an extension Wasm artifact. */
data class WasmtimeExtensionManifest(
    val id: String,
    val name: String,
    val version: String,
    val apiVersion: Int,
    val contract: String,
    val capabilities: Set<WasmtimeExtensionCapability> = emptySet(),
) {
    init {
        require(id.isNotBlank()) { "extension id must not be blank" }
        require(name.isNotBlank()) { "extension name must not be blank" }
        require(version.isNotBlank()) { "extension version must not be blank" }
        require(apiVersion > 0) { "extension apiVersion must be positive" }
        require(contract.isNotBlank()) { "extension contract must not be blank" }
    }
}

/** Parses the deterministic `extension.properties` emitted by the Gradle extension plugin. */
fun parseWasmtimeExtensionManifest(text: String): WasmtimeExtensionManifest {
    val values = text.lineSequence()
        .map(String::trim)
        .filter { it.isNotEmpty() && !it.startsWith('#') }
        .associate { line ->
            val separator = line.indexOf('=')
            require(separator > 0) { "invalid extension manifest line: $line" }
            line.substring(0, separator).trim() to line.substring(separator + 1).trim()
        }
    val capabilities = values["capabilities"].orEmpty()
        .split(',')
        .map(String::trim)
        .filter(String::isNotEmpty)
        .map { raw ->
            WasmtimeExtensionCapability.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: error("unknown extension capability: $raw")
        }
        .toSet()
    return WasmtimeExtensionManifest(
        id = values.getValue("id"),
        name = values.getValue("name"),
        version = values.getValue("version"),
        apiVersion = values.getValue("apiVersion").toInt(),
        contract = values.getValue("contract"),
        capabilities = capabilities,
    )
}

/** Host-side log sink for extension loading, calls, failures, and shutdown. */
fun interface WasmtimeExtensionLogger {
    fun log(event: WasmtimeExtensionLogEvent)
}

data class WasmtimeExtensionLogEvent(
    val extensionId: String?,
    val level: Level,
    val message: String,
    val throwable: Throwable? = null,
) {
    enum class Level { Debug, Info, Warning, Error }
}

/** Resolves host-owned credentials without exposing their secret values to guest memory. */
fun interface WasmtimeCredentialProvider {
    /** Returns headers that the host should inject for [name] and [request]. */
    suspend fun headers(name: String, request: WasmtimeHttpRequest): List<WasmtimeHttpHeader>
}

/** Opens a named host resource as a pull-based byte stream. */
fun interface WasmtimeResourceProvider {
    suspend fun open(name: String): WasmtimeByteStream?
}

/** Handler for one host-owned resource exposed to a Wasm extension by opaque handle. */
fun interface WasmtimeHostResourceHandler {
    suspend fun invoke(operation: Int, payload: ByteArray): ByteArray
}

private data class WasmtimeHostResourceEntry(
    val handler: WasmtimeHostResourceHandler,
    val close: suspend () -> Unit,
)

/**
 * Registry for host-owned behavior/state that a guest can call through opaque handles.
 *
 * Handles are application-level values: callers transport the returned [Long] inside their own CBOR DTO.
 */
class WasmtimeHostResourceRegistry(
    private val maxResources: Int = 4_096,
) {
    private val lock = Mutex()
    private val resources = mutableMapOf<Long, WasmtimeHostResourceEntry>()
    private var nextHandle: Long = 1L

    init {
        require(maxResources > 0) { "maxResources must be positive" }
    }

    suspend fun register(
        handler: WasmtimeHostResourceHandler,
        close: suspend () -> Unit = {},
    ): Long = lock.withLock {
        require(resources.size < maxResources) { "host resource limit exceeded: $maxResources" }
        check(nextHandle > 0L) { "host resource handle space exhausted" }
        val handle = nextHandle++
        resources[handle] = WasmtimeHostResourceEntry(handler, close)
        handle
    }

    /** Registers a callback using the standard CALL operation. */
    suspend fun registerCallback(callback: suspend (ByteArray) -> ByteArray): Long =
        register(
            handler = { operation, payload ->
                require(operation == WasmtimeRemoteResourceOperation.CALL) {
                    "unsupported host callback operation: $operation"
                }
                callback(payload)
            },
        )

    /** Registers a standard pull stream. A `null` value is encoded as end-of-stream. */
    suspend fun registerStream(
        next: suspend () -> ByteArray?,
        close: suspend () -> Unit = {},
    ): Long = register(
        handler = { operation, _ ->
            require(operation == WasmtimeRemoteResourceOperation.NEXT) {
                "unsupported host stream operation: $operation"
            }
            val item = next()
            if (item == null) byteArrayOf(0) else byteArrayOf(1) + item
        },
        close = close,
    )

    /** Registers a host [Flow] as a backpressured pull stream for the guest. */
    suspend fun registerFlow(scope: CoroutineScope, flow: Flow<ByteArray>): Long {
        val channel = Channel<ByteArray>(capacity = 0)
        val job = scope.launch {
            var failure: Throwable? = null
            try {
                flow.collect { channel.send(it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cause: Throwable) {
                failure = cause
            } finally {
                channel.close(failure)
            }
        }
        return try {
            registerStream(
                next = {
                    val result = channel.receiveCatching()
                    result.exceptionOrNull()?.let { throw it }
                    result.getOrNull()
                },
                close = {
                    job.cancel()
                    channel.cancel()
                },
            )
        } catch (error: Throwable) {
            job.cancel()
            channel.cancel()
            throw error
        }
    }

    suspend fun release(handle: Long): Boolean = withContext(NonCancellable) {
        val entry = lock.withLock { resources.remove(handle) } ?: return@withContext false
        try {
            entry.close()
        } catch (_: Throwable) {
        }
        true
    }

    /** Releases every resource in this registry. */
    suspend fun clear(): Unit = withContext(NonCancellable) {
        val entries = lock.withLock {
            resources.values.toList().also { resources.clear() }
        }
        entries.forEach { entry ->
            try {
                entry.close()
            } catch (_: Throwable) {
            }
        }
    }

    internal suspend fun invokeOrNull(handle: Long, operation: Int, payload: ByteArray): ByteArray? {
        if (operation == WasmtimeRemoteResourceOperation.RELEASE) {
            return if (release(handle)) ByteArray(0) else null
        }
        val entry = lock.withLock { resources[handle] } ?: return null
        return entry.handler.invoke(operation, payload)
    }
}

/**
 * HTTP capability wrapper with optional host-owned credential injection.
 *
 * Guest requests select a credential by sending [CREDENTIAL_HEADER]. The marker is stripped before the
 * delegate sees the request; only the host resolves the secret headers.
 */
class WasmtimeHttpService(
    private val delegate: WasmtimeHttpHandler,
    private val credentials: WasmtimeCredentialProvider? = null,
) : WasmtimeHttpHandler {
    override suspend fun execute(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val credentialNames = request.headers
            .filter { it.name.equals(CREDENTIAL_HEADER, ignoreCase = true) }
            .map(WasmtimeHttpHeader::value)
        val clean = request.copy(
            headers = request.headers.filterNot { it.name.equals(CREDENTIAL_HEADER, ignoreCase = true) },
        )
        val injected = if (credentialNames.isEmpty()) emptyList() else {
            val provider = requireNotNull(credentials) { "extension requested a credential but no credential provider is configured" }
            credentialNames.flatMap { provider.headers(it, clean) }
        }
        return delegate.execute(clean.copy(headers = clean.headers + injected))
    }

    companion object {
        const val CREDENTIAL_HEADER: String = "X-Wasmtime-Credential"
    }
}

/** Host capabilities granted to one loaded extension. */
data class WasmtimeHostServices(
    val http: WasmtimeHttpHandler? = null,
    val storage: WasmtimeExtensionStorage? = null,
    val credentials: WasmtimeCredentialProvider? = null,
    val resources: WasmtimeResourceProvider? = null,
    val remoteResources: WasmtimeHostResourceRegistry? = null,
    val logger: WasmtimeExtensionLogger? = null,
    val webSocket: WasmtimeWebSocketHandler? = null,
    val sockets: WasmtimeSocketHandler? = null,
) {
    internal fun createServiceRouter(extensionId: String? = null): WasmtimeHostServiceRouter? {
        val network = http?.let { WasmtimeHttpService(it, credentials) }
        if (network == null &&
            webSocket == null &&
            sockets == null &&
            resources == null &&
            remoteResources == null &&
            logger == null
        ) {
            return null
        }
        return WasmtimeHostServiceRouter(
            network = network,
            credentials = credentials,
            webSocket = webSocket,
            sockets = sockets,
            resources = resources,
            remoteResources = remoteResources,
            logger = logger,
            extensionId = extensionId,
        )
    }

    internal fun effectiveStorage(): WasmtimeStorage? = storage?.toMount()

    /** Creates a standalone [WasmtimeHostServiceDispatcher] for out-of-process worker bridging. */
    fun createServiceDispatcher(extensionId: String? = null): WasmtimeHostServiceDispatcher =
        WasmtimeHostServiceDispatcher(createServiceRouter(extensionId))
}

/**
 * Public handle over [WasmtimeHostServices]'s multiplexed request router so out-of-process hosts
 * can forward guest HTTP, WebSocket, socket, log, resource, and host-callback requests without
 * duplicating protocol routing.
 */
class WasmtimeHostServiceDispatcher internal constructor(
    private val router: WasmtimeHostServiceRouter?,
) : WasmtimeHttpHandler, AutoCloseable {
    override suspend fun execute(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val activeRouter = router ?: return WasmtimeHttpResponse(501)
        return activeRouter.execute(request)
    }

    suspend fun closeAsync() {
        router?.closeAll()
    }

    override fun close() {
        router?.closeSync()
    }
}

@OptIn(ExperimentalAtomicApi::class)
internal class WasmtimeHostServiceRouter(
    private val network: WasmtimeHttpHandler?,
    private val credentials: WasmtimeCredentialProvider?,
    private val webSocket: WasmtimeWebSocketHandler?,
    private val sockets: WasmtimeSocketHandler?,
    private val resources: WasmtimeResourceProvider?,
    private val remoteResources: WasmtimeHostResourceRegistry?,
    private val logger: WasmtimeExtensionLogger?,
    private val extensionId: String?,
) : WasmtimeHttpHandler {
    private val stateLock = AtomicInt(0)
    private var closed: Boolean = false

    private val streams = mutableMapOf<Int, WasmtimeByteStream>()
    private var nextHandle: Int = 1

    private var nextNetHandle: Long = 1L
    private val openWebSockets = mutableMapOf<Long, WasmtimeWebSocketSession>()
    private val openTcpSockets = mutableMapOf<Long, WasmtimeTcpSocket>()
    private val openTcpServerSockets = mutableMapOf<Long, WasmtimeTcpServerSocket>()
    private val openUdpSockets = mutableMapOf<Long, WasmtimeUdpSocket>()

    private inline fun <T> withStateLock(block: () -> T): T {
        while (!stateLock.compareAndSet(0, 1)) {
            // Critical sections only touch in-memory maps and flags; never suspend under this lock.
        }
        try {
            return block()
        } finally {
            stateLock.store(0)
        }
    }

    private suspend inline fun <T> registerOrClose(
        resource: T,
        crossinline register: () -> Long?,
        crossinline closeAsync: suspend (T) -> Unit,
        crossinline closeSyncFallback: (T) -> Unit,
    ): Long? {
        return try {
            coroutineContext.ensureActive()
            val handle = withStateLock {
                if (closed) null else register()
            }
            if (handle == null) {
                closeSafely(resource, closeAsync, closeSyncFallback)
            }
            handle
        } catch (failure: Throwable) {
            closeSafely(resource, closeAsync, closeSyncFallback)
            throw failure
        }
    }

    private suspend inline fun <T> closeSafely(
        resource: T,
        crossinline closeAsync: suspend (T) -> Unit,
        crossinline closeSyncFallback: (T) -> Unit,
    ) {
        withContext(NonCancellable) {
            try {
                closeAsync(resource)
            } catch (_: Throwable) {
                try {
                    closeSyncFallback(resource)
                } catch (_: Throwable) {
                }
            }
        }
    }

    override suspend fun execute(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        if (request.url == LOG_SERVICE_URL) return log(request)
        if (request.url == HOST_RESOURCE_SERVICE_URL) return remoteResource(request)
        if (request.url == KTOR_WASI_WEBSOCKET_URL) return handleWebSocket(request)
        if (request.url == KTOR_WASI_SOCKET_URL) return handleSocket(request)
        if (request.url != RESOURCE_SERVICE_URL) {
            return requireNotNull(network) { "HTTP capability is not available" }.execute(request)
        }
        return when (request.method) {
            RESOURCE_OPEN -> openResource(request)
            RESOURCE_READ -> readResource(request)
            RESOURCE_CLOSE -> closeResource(request)
            else -> WasmtimeHttpResponse(405)
        }
    }

    private suspend fun handleWebSocket(request: WasmtimeHttpRequest): WasmtimeHttpResponse =
        mapServiceError {
            when (request.method) {
                "WS_CONNECT" -> handleWsConnect(request)
                "WS_SEND" -> handleWsSend(request)
                "WS_RECEIVE" -> handleWsReceive(request)
                "WS_CLOSE" -> handleWsClose(request)
                else -> WasmtimeHttpResponse(405)
            }
        }

    private suspend fun handleWsConnect(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handler = webSocket
            ?: return errorResponse(501, "WebSocket capability is not granted")
        val url = request.header(KTOR_WASI_HEADER_URL)
            ?: return errorResponse(400, "Missing $KTOR_WASI_HEADER_URL")
        val credentialNames = request.headers
            .filter { it.name.equals(WasmtimeHttpService.CREDENTIAL_HEADER, ignoreCase = true) }
            .map(WasmtimeHttpHeader::value)
        val cleanHeaders = request.headers.filterNot {
            it.name.startsWith("X-Ktor-Wasi-", ignoreCase = true) ||
                it.name.equals(WasmtimeHttpService.CREDENTIAL_HEADER, ignoreCase = true)
        }
        val injected = resolveWsCredentialHeaders(url, cleanHeaders, credentialNames)
        if (withStateLock { closed }) {
            return errorResponse(503, "Host services are closed")
        }
        val connectResp = handler.connect(
            WasmtimeWebSocketConnectRequest(url = url, headers = cleanHeaders + injected),
        )
        val handle = registerOrClose(
            resource = connectResp.session,
            register = {
                val id = nextNetHandle++
                openWebSockets[id] = connectResp.session
                id
            },
            closeAsync = { it.close() },
            closeSyncFallback = { it.closeNow() },
        ) ?: return errorResponse(503, "Host services are closed")
        return WasmtimeHttpResponse(
            statusCode = 101,
            headers = listOf(WasmtimeHttpHeader(KTOR_WASI_HEADER_HANDLE, handle.toString())) +
                connectResp.responseHeaders,
        )
    }

    private suspend fun resolveWsCredentialHeaders(
        url: String,
        cleanHeaders: List<WasmtimeHttpHeader>,
        credentialNames: List<String>,
    ): List<WasmtimeHttpHeader> {
        if (credentialNames.isEmpty()) return emptyList()
        val provider = credentials
            ?: throw WasmtimePermissionDeniedException(
                "Extension requested a credential but no credential provider is configured",
            )
        val pseudoReq = WasmtimeHttpRequest(method = "GET", url = url, headers = cleanHeaders)
        return credentialNames.flatMap { provider.headers(it, pseudoReq) }
    }

    private suspend fun handleWsSend(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
            ?: return errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
        val session = withStateLock { if (closed) null else openWebSockets[handle] }
            ?: return errorResponse(404, "WebSocket handle $handle not found")
        val type = when (request.header(KTOR_WASI_HEADER_FRAME_TYPE)?.uppercase()) {
            "TEXT" -> WasmtimeWebSocketFrameType.Text
            "BINARY" -> WasmtimeWebSocketFrameType.Binary
            "CLOSE" -> WasmtimeWebSocketFrameType.Close
            "PING" -> WasmtimeWebSocketFrameType.Ping
            "PONG" -> WasmtimeWebSocketFrameType.Pong
            else -> return errorResponse(400, "Invalid frame type")
        }
        val fin = request.header(KTOR_WASI_HEADER_FIN) != "0"
        session.send(WasmtimeWebSocketFrame(type = type, data = request.body, fin = fin))
        return WasmtimeHttpResponse(204)
    }

    private suspend fun handleWsReceive(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
            ?: return errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
        val timeoutMs = request.header(KTOR_WASI_HEADER_TIMEOUT_MS)?.toLongOrNull() ?: 25L
        val session = withStateLock { if (closed) null else openWebSockets[handle] }
            ?: return WasmtimeHttpResponse(204)
        return when (val result = session.receive(timeoutMs)) {
            is WasmtimeReceiveResult.Value -> {
                val frame = result.value
                val typeName = when (frame.type) {
                    WasmtimeWebSocketFrameType.Text -> "TEXT"
                    WasmtimeWebSocketFrameType.Binary -> "BINARY"
                    WasmtimeWebSocketFrameType.Close -> "CLOSE"
                    WasmtimeWebSocketFrameType.Ping -> "PING"
                    WasmtimeWebSocketFrameType.Pong -> "PONG"
                }
                WasmtimeHttpResponse(
                    statusCode = 200,
                    headers = listOf(
                        WasmtimeHttpHeader(KTOR_WASI_HEADER_FRAME_TYPE, typeName),
                        WasmtimeHttpHeader(KTOR_WASI_HEADER_FIN, if (frame.fin) "1" else "0"),
                    ),
                    body = frame.data,
                )
            }
            WasmtimeReceiveResult.Closed -> WasmtimeHttpResponse(204)
            WasmtimeReceiveResult.Timeout -> WasmtimeHttpResponse(408)
        }
    }

    private suspend fun handleWsClose(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
            ?: return errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
        val code = request.header(KTOR_WASI_HEADER_CLOSE_CODE)?.toShortOrNull() ?: 1000.toShort()
        val reason = request.body.decodeToString()
        val session = withStateLock { openWebSockets.remove(handle) }
        if (session != null) {
            closeSafely(session, { it.close(code, reason) }, { it.closeNow() })
        }
        return WasmtimeHttpResponse(204)
    }

    private suspend fun handleSocket(request: WasmtimeHttpRequest): WasmtimeHttpResponse =
        mapServiceError {
            when (request.method) {
                "TCP_CONNECT" -> handleTcpConnect(request)
                "TCP_READ" -> handleTcpRead(request)
                "TCP_WRITE" -> handleTcpWrite(request)
                "TCP_BIND" -> handleTcpBind(request)
                "TCP_ACCEPT" -> handleTcpAccept(request)
                "TCP_CLOSE" -> handleTcpClose(request)
                "UDP_BIND" -> handleUdpBind(request)
                "UDP_CONNECT" -> handleUdpConnect(request)
                "UDP_SEND" -> handleUdpSend(request)
                "UDP_RECEIVE" -> handleUdpReceive(request)
                "UDP_CLOSE" -> handleUdpClose(request)
                else -> WasmtimeHttpResponse(405)
            }
        }

    private suspend fun handleTcpConnect(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handler = sockets
            ?: return errorResponse(501, "TCP socket capability is not granted")
        val host = request.header(KTOR_WASI_HEADER_HOST)
            ?: return errorResponse(400, "Missing $KTOR_WASI_HEADER_HOST")
        val port = request.header(KTOR_WASI_HEADER_PORT)?.toIntOrNull()
            ?: return errorResponse(400, "Missing $KTOR_WASI_HEADER_PORT")
        val timeoutMs = request.header(KTOR_WASI_HEADER_TIMEOUT_MS)?.toLongOrNull()
        val noDelay = request.header(KTOR_WASI_HEADER_NO_DELAY) != "0"
        val keepAlive = request.header(KTOR_WASI_HEADER_KEEP_ALIVE)?.let { it != "0" }
        if (withStateLock { closed }) {
            return errorResponse(503, "Host services are closed")
        }
        val socket = handler.connectTcp(host, port, timeoutMs, noDelay, keepAlive)
        val handle = registerOrClose(
            resource = socket,
            register = {
                val id = nextNetHandle++
                openTcpSockets[id] = socket
                id
            },
            closeAsync = { it.close() },
            closeSyncFallback = { it.closeNow() },
        ) ?: return errorResponse(503, "Host services are closed")
        return WasmtimeHttpResponse(
            statusCode = 200,
            headers = listOf(
                WasmtimeHttpHeader(KTOR_WASI_HEADER_HANDLE, handle.toString()),
                WasmtimeHttpHeader(KTOR_WASI_HEADER_LOCAL_HOST, socket.localAddress.host),
                WasmtimeHttpHeader(KTOR_WASI_HEADER_LOCAL_PORT, socket.localAddress.port.toString()),
                WasmtimeHttpHeader(KTOR_WASI_HEADER_REMOTE_HOST, socket.remoteAddress.host),
                WasmtimeHttpHeader(KTOR_WASI_HEADER_REMOTE_PORT, socket.remoteAddress.port.toString()),
            ),
        )
    }

    private suspend fun handleTcpRead(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
            ?: return errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
        val maxBytes = request.header(KTOR_WASI_HEADER_MAX_BYTES)?.toIntOrNull() ?: 16_384
        val timeoutMs = request.header(KTOR_WASI_HEADER_TIMEOUT_MS)?.toLongOrNull() ?: 25L
        val socket = withStateLock { if (closed) null else openTcpSockets[handle] }
            ?: return WasmtimeHttpResponse(204)
        return when (val result = socket.read(maxBytes, timeoutMs)) {
            is WasmtimeReceiveResult.Value -> WasmtimeHttpResponse(206, body = result.value)
            WasmtimeReceiveResult.Closed -> WasmtimeHttpResponse(204)
            WasmtimeReceiveResult.Timeout -> WasmtimeHttpResponse(408)
        }
    }

    private suspend fun handleTcpWrite(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
            ?: return errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
        val socket = withStateLock { if (closed) null else openTcpSockets[handle] }
            ?: return errorResponse(404, "TCP socket handle $handle not found")
        socket.write(request.body)
        return WasmtimeHttpResponse(204)
    }

    private suspend fun handleTcpBind(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handler = sockets
            ?: return errorResponse(501, "TCP socket capability is not granted")
        val localHost = request.header(KTOR_WASI_HEADER_LOCAL_HOST) ?: "0.0.0.0"
        val localPort = request.header(KTOR_WASI_HEADER_LOCAL_PORT)?.toIntOrNull() ?: 0
        val backlog = request.header(KTOR_WASI_HEADER_BACKLOG)?.toIntOrNull() ?: 511
        val reuseAddress = request.header(KTOR_WASI_HEADER_REUSE_ADDRESS) == "1"
        if (withStateLock { closed }) {
            return errorResponse(503, "Host services are closed")
        }
        val server = handler.bindTcp(localHost, localPort, backlog, reuseAddress)
        val handle = registerOrClose(
            resource = server,
            register = {
                val id = nextNetHandle++
                openTcpServerSockets[id] = server
                id
            },
            closeAsync = { it.close() },
            closeSyncFallback = { it.closeNow() },
        ) ?: return errorResponse(503, "Host services are closed")
        return WasmtimeHttpResponse(
            statusCode = 200,
            headers = listOf(
                WasmtimeHttpHeader(KTOR_WASI_HEADER_HANDLE, handle.toString()),
                WasmtimeHttpHeader(KTOR_WASI_HEADER_LOCAL_HOST, server.localAddress.host),
                WasmtimeHttpHeader(KTOR_WASI_HEADER_LOCAL_PORT, server.localAddress.port.toString()),
            ),
        )
    }

    private suspend fun handleTcpAccept(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
            ?: return errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
        val timeoutMs = request.header(KTOR_WASI_HEADER_TIMEOUT_MS)?.toLongOrNull() ?: 25L
        val server = withStateLock { if (closed) null else openTcpServerSockets[handle] }
            ?: return WasmtimeHttpResponse(204)
        return when (val result = server.accept(timeoutMs)) {
            is WasmtimeReceiveResult.Value -> registerAcceptedTcpSocket(result.value)
            WasmtimeReceiveResult.Closed -> WasmtimeHttpResponse(204)
            WasmtimeReceiveResult.Timeout -> WasmtimeHttpResponse(408)
        }
    }

    private suspend fun registerAcceptedTcpSocket(child: WasmtimeTcpSocket): WasmtimeHttpResponse {
        val childHandle = registerOrClose(
            resource = child,
            register = {
                val id = nextNetHandle++
                openTcpSockets[id] = child
                id
            },
            closeAsync = { it.close() },
            closeSyncFallback = { it.closeNow() },
        ) ?: return errorResponse(503, "Host services are closed")
        return WasmtimeHttpResponse(
            statusCode = 200,
            headers = listOf(
                WasmtimeHttpHeader(KTOR_WASI_HEADER_HANDLE, childHandle.toString()),
                WasmtimeHttpHeader(KTOR_WASI_HEADER_LOCAL_HOST, child.localAddress.host),
                WasmtimeHttpHeader(KTOR_WASI_HEADER_LOCAL_PORT, child.localAddress.port.toString()),
                WasmtimeHttpHeader(KTOR_WASI_HEADER_REMOTE_HOST, child.remoteAddress.host),
                WasmtimeHttpHeader(KTOR_WASI_HEADER_REMOTE_PORT, child.remoteAddress.port.toString()),
            ),
        )
    }

    private suspend fun handleTcpClose(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
            ?: return errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
        val removed = withStateLock {
            openTcpSockets.remove(handle) to openTcpServerSockets.remove(handle)
        }
        removed.first?.let { closeSafely(it, { s -> s.close() }, { s -> s.closeNow() }) }
        removed.second?.let { closeSafely(it, { s -> s.close() }, { s -> s.closeNow() }) }
        return WasmtimeHttpResponse(204)
    }

    private suspend fun handleUdpBind(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handler = sockets
            ?: return errorResponse(501, "UDP socket capability is not granted")
        val localHost = request.header(KTOR_WASI_HEADER_LOCAL_HOST) ?: "0.0.0.0"
        val localPort = request.header(KTOR_WASI_HEADER_LOCAL_PORT)?.toIntOrNull() ?: 0
        val broadcast = request.header(KTOR_WASI_HEADER_BROADCAST) == "1"
        val reuseAddress = request.header(KTOR_WASI_HEADER_REUSE_ADDRESS) == "1"
        if (withStateLock { closed }) {
            return errorResponse(503, "Host services are closed")
        }
        val udp = handler.bindUdp(localHost, localPort, broadcast, reuseAddress)
        val handle = registerOrClose(
            resource = udp,
            register = {
                val id = nextNetHandle++
                openUdpSockets[id] = udp
                id
            },
            closeAsync = { it.close() },
            closeSyncFallback = { it.closeNow() },
        ) ?: return errorResponse(503, "Host services are closed")
        return WasmtimeHttpResponse(
            statusCode = 200,
            headers = listOf(
                WasmtimeHttpHeader(KTOR_WASI_HEADER_HANDLE, handle.toString()),
                WasmtimeHttpHeader(KTOR_WASI_HEADER_LOCAL_HOST, udp.localAddress.host),
                WasmtimeHttpHeader(KTOR_WASI_HEADER_LOCAL_PORT, udp.localAddress.port.toString()),
            ),
        )
    }

    private suspend fun handleUdpConnect(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handler = sockets
            ?: return errorResponse(501, "UDP socket capability is not granted")
        val host = request.header(KTOR_WASI_HEADER_HOST)
            ?: return errorResponse(400, "Missing $KTOR_WASI_HEADER_HOST")
        val port = request.header(KTOR_WASI_HEADER_PORT)?.toIntOrNull()
            ?: return errorResponse(400, "Missing $KTOR_WASI_HEADER_PORT")
        val localHost = request.header(KTOR_WASI_HEADER_LOCAL_HOST)
        val localPort = request.header(KTOR_WASI_HEADER_LOCAL_PORT)?.toIntOrNull() ?: 0
        val broadcast = request.header(KTOR_WASI_HEADER_BROADCAST) == "1"
        val reuseAddress = request.header(KTOR_WASI_HEADER_REUSE_ADDRESS) == "1"
        if (withStateLock { closed }) {
            return errorResponse(503, "Host services are closed")
        }
        val udp = handler.connectUdp(host, port, localHost, localPort, broadcast, reuseAddress)
        val handle = registerOrClose(
            resource = udp,
            register = {
                val id = nextNetHandle++
                openUdpSockets[id] = udp
                id
            },
            closeAsync = { it.close() },
            closeSyncFallback = { it.closeNow() },
        ) ?: return errorResponse(503, "Host services are closed")
        return WasmtimeHttpResponse(
            statusCode = 200,
            headers = buildList {
                add(WasmtimeHttpHeader(KTOR_WASI_HEADER_HANDLE, handle.toString()))
                add(WasmtimeHttpHeader(KTOR_WASI_HEADER_LOCAL_HOST, udp.localAddress.host))
                add(WasmtimeHttpHeader(KTOR_WASI_HEADER_LOCAL_PORT, udp.localAddress.port.toString()))
                udp.remoteAddress?.let { remote ->
                    add(WasmtimeHttpHeader(KTOR_WASI_HEADER_REMOTE_HOST, remote.host))
                    add(WasmtimeHttpHeader(KTOR_WASI_HEADER_REMOTE_PORT, remote.port.toString()))
                }
            },
        )
    }

    private suspend fun handleUdpSend(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
            ?: return errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
        val host = request.header(KTOR_WASI_HEADER_HOST)
            ?: return errorResponse(400, "Missing $KTOR_WASI_HEADER_HOST")
        val port = request.header(KTOR_WASI_HEADER_PORT)?.toIntOrNull()
            ?: return errorResponse(400, "Missing $KTOR_WASI_HEADER_PORT")
        val udp = withStateLock { if (closed) null else openUdpSockets[handle] }
            ?: return errorResponse(404, "UDP socket handle $handle not found")
        udp.send(host, port, request.body)
        return WasmtimeHttpResponse(204)
    }

    private suspend fun handleUdpReceive(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
            ?: return errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
        val timeoutMs = request.header(KTOR_WASI_HEADER_TIMEOUT_MS)?.toLongOrNull() ?: 25L
        val udp = withStateLock { if (closed) null else openUdpSockets[handle] }
            ?: return WasmtimeHttpResponse(204)
        return when (val result = udp.receive(timeoutMs)) {
            is WasmtimeReceiveResult.Value -> {
                val dgram = result.value
                WasmtimeHttpResponse(
                    statusCode = 200,
                    headers = listOf(
                        WasmtimeHttpHeader(KTOR_WASI_HEADER_HOST, dgram.host),
                        WasmtimeHttpHeader(KTOR_WASI_HEADER_PORT, dgram.port.toString()),
                    ),
                    body = dgram.data,
                )
            }
            WasmtimeReceiveResult.Closed -> WasmtimeHttpResponse(204)
            WasmtimeReceiveResult.Timeout -> WasmtimeHttpResponse(408)
        }
    }

    private suspend fun handleUdpClose(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
            ?: return errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
        val udp = withStateLock { openUdpSockets.remove(handle) }
        if (udp != null) {
            closeSafely(udp, { it.close() }, { it.closeNow() })
        }
        return WasmtimeHttpResponse(204)
    }

    internal suspend fun closeAll() {
        withContext(NonCancellable) {
            val snapshot = takeCloseSnapshot()
            snapshot.streams.forEach { try { it.close() } catch (_: Throwable) {} }
            snapshot.ws.forEach { closeSafely(it, { s -> s.close() }, { s -> s.closeNow() }) }
            snapshot.tcp.forEach { closeSafely(it, { s -> s.close() }, { s -> s.closeNow() }) }
            snapshot.srv.forEach { closeSafely(it, { s -> s.close() }, { s -> s.closeNow() }) }
            snapshot.udp.forEach { closeSafely(it, { s -> s.close() }, { s -> s.closeNow() }) }
        }
    }

    internal fun closeSync() {
        val snapshot = takeCloseSnapshot()
        snapshot.ws.forEach { try { it.closeNow() } catch (_: Throwable) {} }
        snapshot.tcp.forEach { try { it.closeNow() } catch (_: Throwable) {} }
        snapshot.srv.forEach { try { it.closeNow() } catch (_: Throwable) {} }
        snapshot.udp.forEach { try { it.closeNow() } catch (_: Throwable) {} }
        snapshot.streams.forEach { try { it.close() } catch (_: Throwable) {} }
    }

    private fun takeCloseSnapshot(): CloseSnapshot = withStateLock {
        closed = true
        CloseSnapshot(
            ws = openWebSockets.values.toList().also { openWebSockets.clear() },
            tcp = openTcpSockets.values.toList().also { openTcpSockets.clear() },
            srv = openTcpServerSockets.values.toList().also { openTcpServerSockets.clear() },
            udp = openUdpSockets.values.toList().also { openUdpSockets.clear() },
            streams = streams.values.toList().also { streams.clear() },
        )
    }

    private class CloseSnapshot(
        val ws: List<WasmtimeWebSocketSession>,
        val tcp: List<WasmtimeTcpSocket>,
        val srv: List<WasmtimeTcpServerSocket>,
        val udp: List<WasmtimeUdpSocket>,
        val streams: List<WasmtimeByteStream>,
    )

    private inline fun mapServiceError(block: () -> WasmtimeHttpResponse): WasmtimeHttpResponse =
        try {
            block()
        } catch (c: CancellationException) {
            throw c
        } catch (e: UnsupportedOperationException) {
            errorResponse(501, e.message ?: "Operation not supported")
        } catch (e: WasmtimePermissionDeniedException) {
            errorResponse(403, e.message ?: "Permission denied")
        } catch (e: WasmtimeTimeoutException) {
            errorResponse(408, e.message ?: "Operation timed out")
        } catch (t: Throwable) {
            errorResponse(502, t.message ?: t::class.simpleName ?: "Host network error")
        }

    private fun errorResponse(statusCode: Int, message: String): WasmtimeHttpResponse =
        WasmtimeHttpResponse(statusCode = statusCode, body = message.encodeToByteArray())

    private suspend fun remoteResource(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val registry = remoteResources ?: return WasmtimeHttpResponse(403)
        if (request.method != HOST_RESOURCE_INVOKE) return WasmtimeHttpResponse(405)
        val handle = request.header(HOST_RESOURCE_HANDLE_HEADER)?.toLongOrNull()
            ?: return WasmtimeHttpResponse(400)
        val operation = request.header(HOST_RESOURCE_OPERATION_HEADER)?.toIntOrNull()
            ?: return WasmtimeHttpResponse(400)
        val result = registry.invokeOrNull(handle, operation, request.body)
            ?: return WasmtimeHttpResponse(404)
        return if (operation == WasmtimeRemoteResourceOperation.RELEASE) {
            WasmtimeHttpResponse(204)
        } else {
            WasmtimeHttpResponse(200, body = result)
        }
    }

    private fun log(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val sink = logger ?: return WasmtimeHttpResponse(403)
        if (request.method != LOG_WRITE) return WasmtimeHttpResponse(405)
        val rawLevel = request.header(LOG_LEVEL_HEADER) ?: return WasmtimeHttpResponse(400)
        val level = WasmtimeExtensionLogEvent.Level.entries.firstOrNull {
            it.name.equals(rawLevel, ignoreCase = true)
        } ?: return WasmtimeHttpResponse(400)
        sink.log(
            WasmtimeExtensionLogEvent(
                extensionId = extensionId,
                level = level,
                message = request.body.decodeToString(),
            )
        )
        return WasmtimeHttpResponse(204)
    }

    private suspend fun openResource(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val provider = resources ?: return WasmtimeHttpResponse(403)
        val name = request.header(RESOURCE_NAME_HEADER) ?: return WasmtimeHttpResponse(400)
        if (withStateLock { closed }) return WasmtimeHttpResponse(503)
        val stream = provider.open(name) ?: return WasmtimeHttpResponse(404)
        val handle = try {
            coroutineContext.ensureActive()
            withStateLock {
                if (closed) null else {
                    val value = nextHandle++
                    streams[value] = stream
                    value
                }
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                try { stream.close() } catch (_: Throwable) {}
            }
            throw failure
        } ?: run {
            withContext(NonCancellable) {
                try { stream.close() } catch (_: Throwable) {}
            }
            return WasmtimeHttpResponse(503)
        }
        return WasmtimeHttpResponse(200, body = handle.toString().encodeToByteArray())
    }

    private suspend fun readResource(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handle = request.header(RESOURCE_HANDLE_HEADER)?.toIntOrNull() ?: return WasmtimeHttpResponse(400)
        val maxBytes = request.header(RESOURCE_MAX_BYTES_HEADER)?.toIntOrNull() ?: return WasmtimeHttpResponse(400)
        if (maxBytes <= 0) return WasmtimeHttpResponse(400)
        val stream = withStateLock { if (closed) null else streams[handle] }
            ?: return WasmtimeHttpResponse(404)
        val chunk = stream.read(maxBytes)
        return if (chunk == null) WasmtimeHttpResponse(204) else WasmtimeHttpResponse(206, body = chunk)
    }

    private suspend fun closeResource(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handle = request.header(RESOURCE_HANDLE_HEADER)?.toIntOrNull() ?: return WasmtimeHttpResponse(400)
        val stream = withStateLock { streams.remove(handle) } ?: return WasmtimeHttpResponse(404)
        withContext(NonCancellable) {
            try {
                stream.close()
            } catch (_: Throwable) {
            }
        }
        return WasmtimeHttpResponse(204)
    }

    private fun WasmtimeHttpRequest.header(name: String): String? =
        headers.firstOrNull { it.name.equals(name, ignoreCase = true) }?.value
}

internal const val RESOURCE_SERVICE_URL: String = "wasmtime://resource"
internal const val RESOURCE_OPEN: String = "RESOURCE_OPEN"
internal const val RESOURCE_READ: String = "RESOURCE_READ"
internal const val RESOURCE_CLOSE: String = "RESOURCE_CLOSE"
internal const val RESOURCE_NAME_HEADER: String = "X-Wasmtime-Resource-Name"
internal const val RESOURCE_HANDLE_HEADER: String = "X-Wasmtime-Resource-Handle"
internal const val RESOURCE_MAX_BYTES_HEADER: String = "X-Wasmtime-Resource-Max-Bytes"
internal const val LOG_SERVICE_URL: String = "wasmtime://log"
internal const val LOG_WRITE: String = "LOG"
internal const val LOG_LEVEL_HEADER: String = "X-Wasmtime-Log-Level"
internal const val HOST_RESOURCE_SERVICE_URL: String = "wasmtime://host-resource"
internal const val HOST_RESOURCE_INVOKE: String = "RESOURCE_INVOKE"
internal const val HOST_RESOURCE_HANDLE_HEADER: String = "X-Wasmtime-Host-Resource-Handle"
internal const val HOST_RESOURCE_OPERATION_HEADER: String = "X-Wasmtime-Host-Resource-Operation"
internal const val KTOR_WASI_WEBSOCKET_URL: String = "ktor-wasi://websocket"
internal const val KTOR_WASI_SOCKET_URL: String = "ktor-wasi://socket"
internal const val KTOR_WASI_HEADER_URL: String = "X-Ktor-Wasi-Url"
internal const val KTOR_WASI_HEADER_HANDLE: String = "X-Ktor-Wasi-Handle"
internal const val KTOR_WASI_HEADER_FRAME_TYPE: String = "X-Ktor-Wasi-Frame-Type"
internal const val KTOR_WASI_HEADER_FIN: String = "X-Ktor-Wasi-Fin"
internal const val KTOR_WASI_HEADER_TIMEOUT_MS: String = "X-Ktor-Wasi-Timeout-Ms"
internal const val KTOR_WASI_HEADER_CLOSE_CODE: String = "X-Ktor-Wasi-Close-Code"
internal const val KTOR_WASI_HEADER_HOST: String = "X-Ktor-Wasi-Host"
internal const val KTOR_WASI_HEADER_PORT: String = "X-Ktor-Wasi-Port"
internal const val KTOR_WASI_HEADER_LOCAL_HOST: String = "X-Ktor-Wasi-Local-Host"
internal const val KTOR_WASI_HEADER_LOCAL_PORT: String = "X-Ktor-Wasi-Local-Port"
internal const val KTOR_WASI_HEADER_REMOTE_HOST: String = "X-Ktor-Wasi-Remote-Host"
internal const val KTOR_WASI_HEADER_REMOTE_PORT: String = "X-Ktor-Wasi-Remote-Port"
internal const val KTOR_WASI_HEADER_MAX_BYTES: String = "X-Ktor-Wasi-Max-Bytes"
internal const val KTOR_WASI_HEADER_NO_DELAY: String = "X-Ktor-Wasi-No-Delay"
internal const val KTOR_WASI_HEADER_KEEP_ALIVE: String = "X-Ktor-Wasi-Keep-Alive"
internal const val KTOR_WASI_HEADER_BACKLOG: String = "X-Ktor-Wasi-Backlog"
internal const val KTOR_WASI_HEADER_BROADCAST: String = "X-Ktor-Wasi-Broadcast"
internal const val KTOR_WASI_HEADER_REUSE_ADDRESS: String = "X-Ktor-Wasi-Reuse-Address"

/** Host backing directory mounted at the standard `/extension` guest namespace. */
data class WasmtimeExtensionStorage(
    val backingPath: String,
    val readOnly: Boolean = false,
    val maxBytes: Long = 64L * 1024L * 1024L,
    val maxEntries: Int = 4_096,
    val maxFileBytes: Long = 16L * 1024L * 1024L,
) {
    init {
        require(backingPath.isNotBlank()) { "backingPath must not be blank" }
    }

    internal fun toMount(): WasmtimeStorage = WasmtimeStorage(
        backingPath = backingPath,
        guestPath = "/extension",
        readOnly = readOnly,
        maxBytes = maxBytes,
        maxEntries = maxEntries,
        maxFileBytes = maxFileBytes,
    )
}

/** Resource descriptor generated by the host Gradle plugin for one packaged extension. */
data class WasmtimeBundledExtension(
    val id: String,
    val name: String,
    val version: String,
    val apiVersion: Int,
    val contract: String,
    val wasmResourcePath: String,
    val manifestResourcePath: String,
)

/** Loads the shared runtime from a generated resource manifest. */
suspend fun loadWasmtimeBundledRuntime(
    manifestResourcePath: String,
    readResource: suspend (path: String) -> ByteArray,
): WasmtimeRuntime {
    val prefix = manifestResourcePath.substringBeforeLast('/', missingDelimiterValue = "")
    val manifest = readResource(manifestResourcePath).decodeToString()
    return loadWasmtimeRuntime(manifest) { fileName ->
        readResource(if (prefix.isEmpty()) fileName else "$prefix/$fileName")
    }
}

/** Loads one generated extension descriptor and validates its packaged manifest before instantiation. */
suspend fun <T> WasmtimeBundledExtension.load(
    readResource: suspend (path: String) -> ByteArray,
    runtime: WasmtimeRuntime? = null,
    services: WasmtimeHostServices = WasmtimeHostServices(),
    limits: WasmtimeLimits = WasmtimeLimits(),
    expectedContract: String = contract,
    proxyFactory: (WasmtimeExtensionTransport) -> T,
): WasmtimeLoadedExtension<T> {
    val manifest = parseWasmtimeExtensionManifest(readResource(manifestResourcePath).decodeToString())
    require(manifest.id == id) { "extension manifest id mismatch: ${manifest.id} != $id" }
    require(manifest.name == name) { "extension manifest name mismatch: ${manifest.name} != $name" }
    require(manifest.version == version) { "extension manifest version mismatch: ${manifest.version} != $version" }
    require(manifest.apiVersion == apiVersion) {
        "extension manifest API version mismatch: ${manifest.apiVersion} != $apiVersion"
    }
    require(manifest.apiVersion == WASMTIME_EXTENSION_API_VERSION) {
        "unsupported Wasmtime extension API version ${manifest.apiVersion}; host supports $WASMTIME_EXTENSION_API_VERSION"
    }
    require(manifest.contract == expectedContract) {
        "extension contract mismatch: ${manifest.contract} != $expectedContract"
    }
    return loadWasmtimeExtension(
        wasm = readResource(wasmResourcePath),
        runtime = runtime,
        manifest = manifest,
        services = services,
        limits = limits,
        proxyFactory = proxyFactory,
    )
}

/** Names used by the recommended single extension storage mount. */
data class WasmtimeStorageNamespace(
    val guestRoot: String = "/extension",
) {
    val persistent: String get() = "$guestRoot/persistent"
    val cache: String get() = "$guestRoot/cache"
    val temporary: String get() = "$guestRoot/temporary"

    init {
        require(guestRoot.startsWith('/') && guestRoot != "/") { "guestRoot must be an absolute non-root path" }
    }
}

/** Loaded typed extension plus the transport that owns its Wasm instance. */
private const val EXTENSION_ON_LOAD_METHOD: Int = Int.MIN_VALUE
private const val EXTENSION_ON_UNLOAD_METHOD: Int = Int.MIN_VALUE + 1

@OptIn(ExperimentalAtomicApi::class)
class WasmtimeLoadedExtension<T> internal constructor(
    val api: T,
    val manifest: WasmtimeExtensionManifest?,
    private val transport: WasmtimeExtensionTransport,
    private val logger: WasmtimeExtensionLogger?,
) : AutoCloseable {
    private val shuttingDown = AtomicInt(0)
    private val closed = AtomicInt(0)

    /** Whether this loaded backend can keep guest-owned resource handles alive across calls. */
    val supportsPersistentResources: Boolean
        get() = transport.supportsPersistentResources

    /** Wraps an opaque handle returned by the guest. */
    fun remoteResource(handle: Long): WasmtimeRemoteResource =
        WasmtimeRemoteResource(transport, handle)

    /** Wraps a guest handle registered as a standard callback resource. */
    fun remoteCallback(handle: Long): WasmtimeRemoteCallback =
        WasmtimeRemoteCallback(transport, handle)

    /** Wraps a guest handle registered as a standard pull-stream resource. */
    fun remoteStream(handle: Long): WasmtimeRemoteStream =
        WasmtimeRemoteStream(transport, handle)

    /**
     * Temporarily pauses execution-deadline enforcement for this extension while the host awaits
     * interactive user input. Close the returned handle to resume the deadline.
     */
    fun pauseExecutionDeadline(): AutoCloseable? = transport.pauseExecutionDeadline()

    /** Runs the guest `onUnload()` lifecycle hook, then releases the transport. */
    suspend fun shutdown() {
        if (closed.load() != 0 || !shuttingDown.compareAndSet(0, 1)) return
        try {
            transport.invoke(EXTENSION_ON_UNLOAD_METHOD)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            logger?.log(
                WasmtimeExtensionLogEvent(
                    manifest?.id,
                    WasmtimeExtensionLogEvent.Level.Warning,
                    "Extension onUnload failed",
                    failure,
                )
            )
        } finally {
            withContext(NonCancellable) {
                if (transport is WasmtimeServiceAwareTransport) {
                    try {
                        transport.closeHostServices()
                    } catch (_: Throwable) {
                    }
                }
                close()
            }
        }
    }

    /** Immediately releases the Wasm transport without suspending. */
    override fun close() {
        shuttingDown.store(1)
        if (!closed.compareAndSet(0, 1)) return
        transport.close()
        logger?.log(
            WasmtimeExtensionLogEvent(
                manifest?.id,
                WasmtimeExtensionLogEvent.Level.Info,
                "Extension closed",
            )
        )
    }
}

private fun validateWasmtimeExtensionCapabilities(
    manifest: WasmtimeExtensionManifest,
    services: WasmtimeHostServices,
) {
    val missing = manifest.capabilities.filterNot { capability ->
        when (capability) {
            WasmtimeExtensionCapability.Http -> services.http != null
            WasmtimeExtensionCapability.WebSockets -> services.webSocket != null
            WasmtimeExtensionCapability.Tcp,
            WasmtimeExtensionCapability.Udp -> services.sockets != null
            WasmtimeExtensionCapability.PersistentStorage,
            WasmtimeExtensionCapability.CacheStorage,
            WasmtimeExtensionCapability.TemporaryStorage -> services.storage != null
            WasmtimeExtensionCapability.Credentials -> (services.http != null || services.webSocket != null) && services.credentials != null
            WasmtimeExtensionCapability.Logging -> services.logger != null
            WasmtimeExtensionCapability.Streaming -> services.resources != null
            WasmtimeExtensionCapability.HostResources -> services.remoteResources != null
        }
    }
    require(missing.isEmpty()) {
        "extension ${manifest.id} requires host capabilities that were not granted: ${missing.joinToString()}"
    }
}

/**
 * Loads a typed extension using its generated proxy factory.
 *
 * Generated host code can pass `::MyContractWasmtimeProxy` as [proxyFactory].
 */
suspend fun <T> loadWasmtimeExtension(
    wasm: ByteArray,
    runtime: WasmtimeRuntime? = null,
    manifest: WasmtimeExtensionManifest? = null,
    services: WasmtimeHostServices = WasmtimeHostServices(),
    limits: WasmtimeLimits = WasmtimeLimits(),
    maxArgumentBytes: Int = limits.maxHostCallBytes,
    maxResultBytes: Int = 16 * 1024 * 1024,
    proxyFactory: (WasmtimeExtensionTransport) -> T,
): WasmtimeLoadedExtension<T> {
    manifest?.let {
        require(it.apiVersion == WASMTIME_EXTENSION_API_VERSION) {
            "unsupported Wasmtime extension API version ${it.apiVersion}; host supports $WASMTIME_EXTENSION_API_VERSION"
        }
        validateWasmtimeExtensionCapabilities(it, services)
    }
    services.logger?.log(
        WasmtimeExtensionLogEvent(
            manifest?.id,
            WasmtimeExtensionLogEvent.Level.Info,
            "Loading extension${manifest?.let { " ${it.name} ${it.version}" }.orEmpty()}",
        )
    )
    val transport = createWasmtimeExtensionTransport(
        wasm = wasm,
        limits = limits,
        services = services,
        runtime = runtime,
        manifest = manifest,
        maxArgumentBytes = maxArgumentBytes,
        maxResultBytes = maxResultBytes,
    )
    return loadWasmtimeExtensionWithTransport(
        transport = transport,
        manifest = manifest,
        logger = services.logger,
        proxyFactory = proxyFactory,
    )
}

/**
 * Runs the standard guest `onLoad()` lifecycle hook over a caller-supplied [transport] (for example
 * an out-of-process IPC transport) and wraps it in a [WasmtimeLoadedExtension].
 */
suspend fun <T> loadWasmtimeExtensionWithTransport(
    transport: WasmtimeExtensionTransport,
    manifest: WasmtimeExtensionManifest? = null,
    logger: WasmtimeExtensionLogger? = null,
    closeHostServices: (suspend () -> Unit)? = null,
    proxyFactory: (WasmtimeExtensionTransport) -> T,
): WasmtimeLoadedExtension<T> {
    val effectiveTransport = if (closeHostServices != null && transport !is WasmtimeServiceAwareTransport) {
        object : WasmtimeServiceAwareTransport, WasmtimeExtensionTransport by transport {
            override suspend fun closeHostServices() {
                closeHostServices.invoke()
            }
        }
    } else {
        transport
    }
    try {
        effectiveTransport.invoke(EXTENSION_ON_LOAD_METHOD)
    } catch (failure: Throwable) {
        effectiveTransport.close()
        logger?.log(
            WasmtimeExtensionLogEvent(
                manifest?.id,
                WasmtimeExtensionLogEvent.Level.Error,
                "Extension onLoad failed",
                failure,
            )
        )
        throw failure
    }
    return WasmtimeLoadedExtension(proxyFactory(effectiveTransport), manifest, effectiveTransport, logger)
}

/** Test helper that guarantees the extension transport is closed after [block]. */
suspend fun <T, R> withWasmtimeExtension(
    wasm: ByteArray,
    runtime: WasmtimeRuntime? = null,
    manifest: WasmtimeExtensionManifest? = null,
    services: WasmtimeHostServices = WasmtimeHostServices(),
    limits: WasmtimeLimits = WasmtimeLimits(),
    proxyFactory: (WasmtimeExtensionTransport) -> T,
    block: suspend (T) -> R,
): R {
    val loaded = loadWasmtimeExtension(
        wasm = wasm,
        runtime = runtime,
        manifest = manifest,
        services = services,
        limits = limits,
        proxyFactory = proxyFactory,
    )
    return try {
        block(loaded.api)
    } finally {
        try {
            loaded.shutdown()
        } finally {
            loaded.close()
        }
    }
}

/** Pull-based byte stream for large host-side payloads. */
class WasmtimeByteStream internal constructor(
    private val readChunk: suspend (maxBytes: Int) -> ByteArray?,
    private val closeAction: () -> Unit = {},
) {
    suspend fun read(maxBytes: Int = 64 * 1024): ByteArray? {
        require(maxBytes > 0) { "maxBytes must be positive" }
        return readChunk(maxBytes)
    }

    fun close() { closeAction() }
}

/** Creates a host resource stream whose data is requested lazily in bounded chunks by the guest. */
fun wasmtimeByteStream(
    readChunk: suspend (maxBytes: Int) -> ByteArray?,
    close: () -> Unit = {},
): WasmtimeByteStream = WasmtimeByteStream(readChunk, close)

/** Creates a chunked stream over existing bytes. Useful for adapters while avoiding giant downstream copies. */
fun ByteArray.asWasmtimeByteStream(): WasmtimeByteStream {
    var offset = 0
    return WasmtimeByteStream(readChunk = { maxBytes ->
        if (offset >= size) null else {
            val end = (offset + maxBytes).coerceAtMost(size)
            copyOfRange(offset, end).also { offset = end }
        }
    })
}
