package dev.brahmkshatriya.wasmtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

public const val WASMTIME_EXTENSION_API_VERSION: Int = 2

/** Capabilities declared by an extension bundle. They describe requirements; the host still chooses what to grant. */
public enum class WasmtimeExtensionCapability {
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
public data class WasmtimeExtensionManifest(
    public val id: String,
    public val name: String,
    public val version: String,
    public val apiVersion: Int,
    public val contract: String,
    public val capabilities: Set<WasmtimeExtensionCapability> = emptySet(),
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
public fun parseWasmtimeExtensionManifest(text: String): WasmtimeExtensionManifest {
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
public fun interface WasmtimeExtensionLogger {
    public fun log(event: WasmtimeExtensionLogEvent)
}

public data class WasmtimeExtensionLogEvent(
    public val extensionId: String?,
    public val level: Level,
    public val message: String,
    public val throwable: Throwable? = null,
) {
    public enum class Level { Debug, Info, Warning, Error }
}

/** Resolves host-owned credentials without exposing their secret values to guest memory. */
public fun interface WasmtimeCredentialProvider {
    /** Returns headers that the host should inject for [name] and [request]. */
    public suspend fun headers(name: String, request: WasmtimeHttpRequest): List<WasmtimeHttpHeader>
}

/** Opens a named host resource as a pull-based byte stream. */
public fun interface WasmtimeResourceProvider {
    public suspend fun open(name: String): WasmtimeByteStream?
}

/** Handler for one host-owned resource exposed to a Wasm extension by opaque handle. */
public fun interface WasmtimeHostResourceHandler {
    public suspend fun invoke(operation: Int, payload: ByteArray): ByteArray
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
public class WasmtimeHostResourceRegistry(
    private val maxResources: Int = 4_096,
) {
    private val lock = Mutex()
    private val resources = mutableMapOf<Long, WasmtimeHostResourceEntry>()
    private var nextHandle: Long = 1L

    init {
        require(maxResources > 0) { "maxResources must be positive" }
    }

    public suspend fun register(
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
    public suspend fun registerCallback(callback: suspend (ByteArray) -> ByteArray): Long =
        register(
            handler = { operation, payload ->
                require(operation == WasmtimeRemoteResourceOperation.CALL) {
                    "unsupported host callback operation: $operation"
                }
                callback(payload)
            },
        )

    /** Registers a standard pull stream. A `null` value is encoded as end-of-stream. */
    public suspend fun registerStream(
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
    public suspend fun registerFlow(scope: CoroutineScope, flow: Flow<ByteArray>): Long {
        val channel = Channel<ByteArray>(capacity = 0)
        val job = scope.launch {
            try {
                flow.collect { channel.send(it) }
            } finally {
                channel.close()
            }
        }
        return try {
            registerStream(
                next = { channel.receiveCatching().getOrNull() },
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

    public suspend fun release(handle: Long): Boolean {
        val entry = lock.withLock { resources.remove(handle) } ?: return false
        entry.close()
        return true
    }

    /** Releases every resource in this registry. */
    public suspend fun clear() {
        val entries = lock.withLock {
            resources.values.toList().also { resources.clear() }
        }
        entries.forEach { it.close() }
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
public class WasmtimeHttpService(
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

    public companion object {
        public const val CREDENTIAL_HEADER: String = "X-Wasmtime-Credential"
    }
}

/** Host capabilities granted to one loaded extension. */
public data class WasmtimeHostServices(
    public val http: WasmtimeHttpHandler? = null,
    public val storage: WasmtimeExtensionStorage? = null,
    public val credentials: WasmtimeCredentialProvider? = null,
    public val resources: WasmtimeResourceProvider? = null,
    public val remoteResources: WasmtimeHostResourceRegistry? = null,
    public val logger: WasmtimeExtensionLogger? = null,
    public val webSocket: WasmtimeWebSocketHandler? = null,
    public val sockets: WasmtimeSocketHandler? = null,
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

    internal fun effectiveHttp(extensionId: String? = null): WasmtimeHttpHandler? =
        createServiceRouter(extensionId)

    internal fun effectiveStorage(): WasmtimeStorage? = storage?.toMount()
}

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
    private val streamLock = Mutex()
    private val streams = mutableMapOf<Int, WasmtimeByteStream>()
    private var nextHandle: Int = 1

    private val netLock = Mutex()
    private var nextNetHandle: Long = 1L
    private val openWebSockets = mutableMapOf<Long, WasmtimeWebSocketSession>()
    private val openTcpSockets = mutableMapOf<Long, WasmtimeTcpSocket>()
    private val openTcpServerSockets = mutableMapOf<Long, WasmtimeTcpServerSocket>()
    private val openUdpSockets = mutableMapOf<Long, WasmtimeUdpSocket>()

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

    private suspend fun handleWebSocket(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        return mapServiceError {
            when (request.method) {
                "WS_CONNECT" -> {
                    val handler = webSocket
                        ?: return@mapServiceError errorResponse(501, "WebSocket capability is not granted")
                    val url = request.header(KTOR_WASI_HEADER_URL)
                        ?: return@mapServiceError errorResponse(400, "Missing $KTOR_WASI_HEADER_URL")
                    val credentialNames = request.headers
                        .filter { it.name.equals(WasmtimeHttpService.CREDENTIAL_HEADER, ignoreCase = true) }
                        .map(WasmtimeHttpHeader::value)
                    val cleanHeaders = request.headers.filterNot {
                        it.name.startsWith("X-Ktor-Wasi-", ignoreCase = true) ||
                            it.name.equals(WasmtimeHttpService.CREDENTIAL_HEADER, ignoreCase = true)
                    }
                    val injected = if (credentialNames.isEmpty()) {
                        emptyList()
                    } else {
                        val provider = credentials
                            ?: throw WasmtimePermissionDeniedException(
                                "Extension requested a credential but no credential provider is configured",
                            )
                        val pseudoReq = WasmtimeHttpRequest(method = "GET", url = url, headers = cleanHeaders)
                        credentialNames.flatMap { provider.headers(it, pseudoReq) }
                    }
                    val connectResp = handler.connect(
                        WasmtimeWebSocketConnectRequest(url = url, headers = cleanHeaders + injected),
                    )
                    val handle = netLock.withLock {
                        val id = nextNetHandle++
                        openWebSockets[id] = connectResp.session
                        id
                    }
                    WasmtimeHttpResponse(
                        statusCode = 101,
                        headers = listOf(WasmtimeHttpHeader(KTOR_WASI_HEADER_HANDLE, handle.toString())) +
                            connectResp.responseHeaders,
                    )
                }

                "WS_SEND" -> {
                    val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
                        ?: return@mapServiceError errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
                    val session = netLock.withLock { openWebSockets[handle] }
                        ?: return@mapServiceError errorResponse(404, "WebSocket handle $handle not found")
                    val type = when (request.header(KTOR_WASI_HEADER_FRAME_TYPE)?.uppercase()) {
                        "TEXT" -> WasmtimeWebSocketFrameType.Text
                        "BINARY" -> WasmtimeWebSocketFrameType.Binary
                        "CLOSE" -> WasmtimeWebSocketFrameType.Close
                        "PING" -> WasmtimeWebSocketFrameType.Ping
                        "PONG" -> WasmtimeWebSocketFrameType.Pong
                        else -> return@mapServiceError errorResponse(400, "Invalid frame type")
                    }
                    val fin = request.header(KTOR_WASI_HEADER_FIN) != "0"
                    session.send(WasmtimeWebSocketFrame(type = type, data = request.body, fin = fin))
                    WasmtimeHttpResponse(204)
                }

                "WS_RECEIVE" -> {
                    val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
                        ?: return@mapServiceError errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
                    val timeoutMs = request.header(KTOR_WASI_HEADER_TIMEOUT_MS)?.toLongOrNull() ?: 25L
                    val session = netLock.withLock { openWebSockets[handle] }
                        ?: return@mapServiceError WasmtimeHttpResponse(204)
                    when (val result = session.receive(timeoutMs)) {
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

                "WS_CLOSE" -> {
                    val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
                        ?: return@mapServiceError errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
                    val code = request.header(KTOR_WASI_HEADER_CLOSE_CODE)?.toShortOrNull() ?: 1000.toShort()
                    val reason = request.body.decodeToString()
                    val session = netLock.withLock { openWebSockets.remove(handle) }
                    session?.close(code, reason)
                    WasmtimeHttpResponse(204)
                }

                else -> WasmtimeHttpResponse(405)
            }
        }
    }

    private suspend fun handleSocket(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        return mapServiceError {
            when (request.method) {
                "TCP_CONNECT" -> {
                    val handler = sockets
                        ?: return@mapServiceError errorResponse(501, "TCP socket capability is not granted")
                    val host = request.header(KTOR_WASI_HEADER_HOST)
                        ?: return@mapServiceError errorResponse(400, "Missing $KTOR_WASI_HEADER_HOST")
                    val port = request.header(KTOR_WASI_HEADER_PORT)?.toIntOrNull()
                        ?: return@mapServiceError errorResponse(400, "Missing $KTOR_WASI_HEADER_PORT")
                    val timeoutMs = request.header(KTOR_WASI_HEADER_TIMEOUT_MS)?.toLongOrNull()
                    val noDelay = request.header(KTOR_WASI_HEADER_NO_DELAY) != "0"
                    val keepAlive = request.header(KTOR_WASI_HEADER_KEEP_ALIVE)?.let { it != "0" }
                    val socket = handler.connectTcp(host, port, timeoutMs, noDelay, keepAlive)
                    val handle = netLock.withLock {
                        val id = nextNetHandle++
                        openTcpSockets[id] = socket
                        id
                    }
                    WasmtimeHttpResponse(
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

                "TCP_READ" -> {
                    val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
                        ?: return@mapServiceError errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
                    val maxBytes = request.header(KTOR_WASI_HEADER_MAX_BYTES)?.toIntOrNull() ?: 16_384
                    val timeoutMs = request.header(KTOR_WASI_HEADER_TIMEOUT_MS)?.toLongOrNull() ?: 25L
                    val socket = netLock.withLock { openTcpSockets[handle] }
                        ?: return@mapServiceError WasmtimeHttpResponse(204)
                    when (val result = socket.read(maxBytes, timeoutMs)) {
                        is WasmtimeReceiveResult.Value -> WasmtimeHttpResponse(206, body = result.value)
                        WasmtimeReceiveResult.Closed -> WasmtimeHttpResponse(204)
                        WasmtimeReceiveResult.Timeout -> WasmtimeHttpResponse(408)
                    }
                }

                "TCP_WRITE" -> {
                    val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
                        ?: return@mapServiceError errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
                    val socket = netLock.withLock { openTcpSockets[handle] }
                        ?: return@mapServiceError errorResponse(404, "TCP socket handle $handle not found")
                    socket.write(request.body)
                    WasmtimeHttpResponse(204)
                }

                "TCP_BIND" -> {
                    val handler = sockets
                        ?: return@mapServiceError errorResponse(501, "TCP socket capability is not granted")
                    val localHost = request.header(KTOR_WASI_HEADER_LOCAL_HOST) ?: "0.0.0.0"
                    val localPort = request.header(KTOR_WASI_HEADER_LOCAL_PORT)?.toIntOrNull() ?: 0
                    val backlog = request.header(KTOR_WASI_HEADER_BACKLOG)?.toIntOrNull() ?: 511
                    val reuseAddress = request.header(KTOR_WASI_HEADER_REUSE_ADDRESS) == "1"
                    val server = handler.bindTcp(localHost, localPort, backlog, reuseAddress)
                    val handle = netLock.withLock {
                        val id = nextNetHandle++
                        openTcpServerSockets[id] = server
                        id
                    }
                    WasmtimeHttpResponse(
                        statusCode = 200,
                        headers = listOf(
                            WasmtimeHttpHeader(KTOR_WASI_HEADER_HANDLE, handle.toString()),
                            WasmtimeHttpHeader(KTOR_WASI_HEADER_LOCAL_HOST, server.localAddress.host),
                            WasmtimeHttpHeader(KTOR_WASI_HEADER_LOCAL_PORT, server.localAddress.port.toString()),
                        ),
                    )
                }

                "TCP_ACCEPT" -> {
                    val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
                        ?: return@mapServiceError errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
                    val timeoutMs = request.header(KTOR_WASI_HEADER_TIMEOUT_MS)?.toLongOrNull() ?: 25L
                    val server = netLock.withLock { openTcpServerSockets[handle] }
                        ?: return@mapServiceError WasmtimeHttpResponse(204)
                    when (val result = server.accept(timeoutMs)) {
                        is WasmtimeReceiveResult.Value -> {
                            val child = result.value
                            val childHandle = netLock.withLock {
                                val id = nextNetHandle++
                                openTcpSockets[id] = child
                                id
                            }
                            WasmtimeHttpResponse(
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
                        WasmtimeReceiveResult.Closed -> WasmtimeHttpResponse(204)
                        WasmtimeReceiveResult.Timeout -> WasmtimeHttpResponse(408)
                    }
                }

                "TCP_CLOSE" -> {
                    val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
                        ?: return@mapServiceError errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
                    val removed = netLock.withLock {
                        openTcpSockets.remove(handle) to openTcpServerSockets.remove(handle)
                    }
                    removed.first?.close()
                    removed.second?.close()
                    WasmtimeHttpResponse(204)
                }

                "UDP_BIND" -> {
                    val handler = sockets
                        ?: return@mapServiceError errorResponse(501, "UDP socket capability is not granted")
                    val localHost = request.header(KTOR_WASI_HEADER_LOCAL_HOST) ?: "0.0.0.0"
                    val localPort = request.header(KTOR_WASI_HEADER_LOCAL_PORT)?.toIntOrNull() ?: 0
                    val broadcast = request.header(KTOR_WASI_HEADER_BROADCAST) == "1"
                    val reuseAddress = request.header(KTOR_WASI_HEADER_REUSE_ADDRESS) == "1"
                    val udp = handler.bindUdp(localHost, localPort, broadcast, reuseAddress)
                    val handle = netLock.withLock {
                        val id = nextNetHandle++
                        openUdpSockets[id] = udp
                        id
                    }
                    WasmtimeHttpResponse(
                        statusCode = 200,
                        headers = listOf(
                            WasmtimeHttpHeader(KTOR_WASI_HEADER_HANDLE, handle.toString()),
                            WasmtimeHttpHeader(KTOR_WASI_HEADER_LOCAL_HOST, udp.localAddress.host),
                            WasmtimeHttpHeader(KTOR_WASI_HEADER_LOCAL_PORT, udp.localAddress.port.toString()),
                        ),
                    )
                }

                "UDP_CONNECT" -> {
                    val handler = sockets
                        ?: return@mapServiceError errorResponse(501, "UDP socket capability is not granted")
                    val host = request.header(KTOR_WASI_HEADER_HOST)
                        ?: return@mapServiceError errorResponse(400, "Missing $KTOR_WASI_HEADER_HOST")
                    val port = request.header(KTOR_WASI_HEADER_PORT)?.toIntOrNull()
                        ?: return@mapServiceError errorResponse(400, "Missing $KTOR_WASI_HEADER_PORT")
                    val localHost = request.header(KTOR_WASI_HEADER_LOCAL_HOST)
                    val localPort = request.header(KTOR_WASI_HEADER_LOCAL_PORT)?.toIntOrNull() ?: 0
                    val broadcast = request.header(KTOR_WASI_HEADER_BROADCAST) == "1"
                    val reuseAddress = request.header(KTOR_WASI_HEADER_REUSE_ADDRESS) == "1"
                    val udp = handler.connectUdp(host, port, localHost, localPort, broadcast, reuseAddress)
                    val handle = netLock.withLock {
                        val id = nextNetHandle++
                        openUdpSockets[id] = udp
                        id
                    }
                    WasmtimeHttpResponse(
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

                "UDP_SEND" -> {
                    val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
                        ?: return@mapServiceError errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
                    val host = request.header(KTOR_WASI_HEADER_HOST)
                        ?: return@mapServiceError errorResponse(400, "Missing $KTOR_WASI_HEADER_HOST")
                    val port = request.header(KTOR_WASI_HEADER_PORT)?.toIntOrNull()
                        ?: return@mapServiceError errorResponse(400, "Missing $KTOR_WASI_HEADER_PORT")
                    val udp = netLock.withLock { openUdpSockets[handle] }
                        ?: return@mapServiceError errorResponse(404, "UDP socket handle $handle not found")
                    udp.send(host, port, request.body)
                    WasmtimeHttpResponse(204)
                }

                "UDP_RECEIVE" -> {
                    val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
                        ?: return@mapServiceError errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
                    val timeoutMs = request.header(KTOR_WASI_HEADER_TIMEOUT_MS)?.toLongOrNull() ?: 25L
                    val udp = netLock.withLock { openUdpSockets[handle] }
                        ?: return@mapServiceError WasmtimeHttpResponse(204)
                    when (val result = udp.receive(timeoutMs)) {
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

                "UDP_CLOSE" -> {
                    val handle = request.header(KTOR_WASI_HEADER_HANDLE)?.toLongOrNull()
                        ?: return@mapServiceError errorResponse(400, "Missing $KTOR_WASI_HEADER_HANDLE")
                    val udp = netLock.withLock { openUdpSockets.remove(handle) }
                    udp?.close()
                    WasmtimeHttpResponse(204)
                }

                else -> WasmtimeHttpResponse(405)
            }
        }
    }

    internal suspend fun closeAll() {
        val streamList = streamLock.withLock {
            streams.values.toList().also { streams.clear() }
        }
        streamList.forEach { try { it.close() } catch (_: Throwable) {} }

        val snapshot = netLock.withLock {
            val ws = openWebSockets.values.toList().also { openWebSockets.clear() }
            val tcp = openTcpSockets.values.toList().also { openTcpSockets.clear() }
            val srv = openTcpServerSockets.values.toList().also { openTcpServerSockets.clear() }
            val udp = openUdpSockets.values.toList().also { openUdpSockets.clear() }
            Quad(ws, tcp, srv, udp)
        }
        snapshot.a.forEach { try { it.close() } catch (_: Throwable) {} }
        snapshot.b.forEach { try { it.close() } catch (_: Throwable) {} }
        snapshot.c.forEach { try { it.close() } catch (_: Throwable) {} }
        snapshot.d.forEach { try { it.close() } catch (_: Throwable) {} }
    }

    internal fun closeSync() {
        val wsList = openWebSockets.values.toList().also { openWebSockets.clear() }
        val tcpList = openTcpSockets.values.toList().also { openTcpSockets.clear() }
        val serverList = openTcpServerSockets.values.toList().also { openTcpServerSockets.clear() }
        val udpList = openUdpSockets.values.toList().also { openUdpSockets.clear() }
        val streamList = streams.values.toList().also { streams.clear() }
        wsList.forEach { try { it.closeNow() } catch (_: Throwable) {} }
        tcpList.forEach { try { it.closeNow() } catch (_: Throwable) {} }
        serverList.forEach { try { it.closeNow() } catch (_: Throwable) {} }
        udpList.forEach { try { it.closeNow() } catch (_: Throwable) {} }
        streamList.forEach { try { it.close() } catch (_: Throwable) {} }
    }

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

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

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
        val stream = provider.open(name) ?: return WasmtimeHttpResponse(404)
        val handle = streamLock.withLock {
            val value = nextHandle++
            streams[value] = stream
            value
        }
        return WasmtimeHttpResponse(200, body = handle.toString().encodeToByteArray())
    }

    private suspend fun readResource(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handle = request.header(RESOURCE_HANDLE_HEADER)?.toIntOrNull() ?: return WasmtimeHttpResponse(400)
        val maxBytes = request.header(RESOURCE_MAX_BYTES_HEADER)?.toIntOrNull() ?: return WasmtimeHttpResponse(400)
        if (maxBytes <= 0) return WasmtimeHttpResponse(400)
        return streamLock.withLock {
            val stream = streams[handle] ?: return@withLock WasmtimeHttpResponse(404)
            val chunk = stream.read(maxBytes)
            if (chunk == null) WasmtimeHttpResponse(204) else WasmtimeHttpResponse(206, body = chunk)
        }
    }

    private suspend fun closeResource(request: WasmtimeHttpRequest): WasmtimeHttpResponse {
        val handle = request.header(RESOURCE_HANDLE_HEADER)?.toIntOrNull() ?: return WasmtimeHttpResponse(400)
        val stream = streamLock.withLock { streams.remove(handle) } ?: return WasmtimeHttpResponse(404)
        stream.close()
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
public data class WasmtimeExtensionStorage(
    public val backingPath: String,
    public val readOnly: Boolean = false,
    public val maxBytes: Long = 64L * 1024L * 1024L,
    public val maxEntries: Int = 4_096,
    public val maxFileBytes: Long = 16L * 1024L * 1024L,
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
public data class WasmtimeBundledExtension(
    public val id: String,
    public val name: String,
    public val version: String,
    public val apiVersion: Int,
    public val contract: String,
    public val wasmResourcePath: String,
    public val manifestResourcePath: String,
)

/** Loads the shared runtime from a generated resource manifest. */
public suspend fun loadWasmtimeBundledRuntime(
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
public suspend fun <T> WasmtimeBundledExtension.load(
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
public data class WasmtimeStorageNamespace(
    public val guestRoot: String = "/extension",
) {
    public val persistent: String get() = "$guestRoot/persistent"
    public val cache: String get() = "$guestRoot/cache"
    public val temporary: String get() = "$guestRoot/temporary"

    init {
        require(guestRoot.startsWith('/') && guestRoot != "/") { "guestRoot must be an absolute non-root path" }
    }
}

/** Loaded typed extension plus the transport that owns its Wasm instance. */
private const val EXTENSION_ON_LOAD_METHOD: Int = Int.MIN_VALUE
private const val EXTENSION_ON_UNLOAD_METHOD: Int = Int.MIN_VALUE + 1

public class WasmtimeLoadedExtension<T> internal constructor(
    public val api: T,
    public val manifest: WasmtimeExtensionManifest?,
    private val transport: WasmtimeExtensionTransport,
    private val logger: WasmtimeExtensionLogger?,
) : AutoCloseable {
    private var closed: Boolean = false

    /** Whether this loaded backend can keep guest-owned resource handles alive across calls. */
    public val supportsPersistentResources: Boolean
        get() = transport.supportsPersistentResources

    /** Wraps an opaque handle returned by the guest. */
    public fun remoteResource(handle: Long): WasmtimeRemoteResource =
        WasmtimeRemoteResource(transport, handle)

    /** Wraps a guest handle registered as a standard callback resource. */
    public fun remoteCallback(handle: Long): WasmtimeRemoteCallback =
        WasmtimeRemoteCallback(transport, handle)

    /** Wraps a guest handle registered as a standard pull-stream resource. */
    public fun remoteStream(handle: Long): WasmtimeRemoteStream =
        WasmtimeRemoteStream(transport, handle)

    /** Runs the guest `onUnload()` lifecycle hook, then releases the transport. */
    public suspend fun shutdown() {
        if (closed) return
        try {
            transport.invoke(EXTENSION_ON_UNLOAD_METHOD)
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
            if (transport is WasmtimeServiceAwareTransport) {
                try {
                    transport.closeHostServices()
                } catch (_: Throwable) {
                }
            }
            close()
        }
    }

    /** Immediately releases the Wasm transport without suspending. */
    override fun close() {
        if (closed) return
        closed = true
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
public suspend fun <T> loadWasmtimeExtension(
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
    try {
        transport.invoke(EXTENSION_ON_LOAD_METHOD)
    } catch (failure: Throwable) {
        transport.close()
        services.logger?.log(
            WasmtimeExtensionLogEvent(
                manifest?.id,
                WasmtimeExtensionLogEvent.Level.Error,
                "Extension onLoad failed",
                failure,
            )
        )
        throw failure
    }
    return WasmtimeLoadedExtension(proxyFactory(transport), manifest, transport, services.logger)
}

/** Test helper that guarantees the extension transport is closed after [block]. */
public suspend fun <T, R> withWasmtimeExtension(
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
        loaded.shutdown()
    }
}

/** Pull-based byte stream for large host-side payloads. */
public class WasmtimeByteStream internal constructor(
    private val readChunk: suspend (maxBytes: Int) -> ByteArray?,
    private val closeAction: () -> Unit = {},
) {
    public suspend fun read(maxBytes: Int = 64 * 1024): ByteArray? {
        require(maxBytes > 0) { "maxBytes must be positive" }
        return readChunk(maxBytes)
    }

    public fun close() { closeAction() }
}

/** Creates a host resource stream whose data is requested lazily in bounded chunks by the guest. */
public fun wasmtimeByteStream(
    readChunk: suspend (maxBytes: Int) -> ByteArray?,
    close: () -> Unit = {},
): WasmtimeByteStream = WasmtimeByteStream(readChunk, close)

/** Creates a chunked stream over existing bytes. Useful for adapters while avoiding giant downstream copies. */
public fun ByteArray.asWasmtimeByteStream(): WasmtimeByteStream {
    var offset = 0
    return WasmtimeByteStream(readChunk = { maxBytes ->
        if (offset >= size) null else {
            val end = (offset + maxBytes).coerceAtMost(size)
            copyOfRange(offset, end).also { offset = end }
        }
    })
}
