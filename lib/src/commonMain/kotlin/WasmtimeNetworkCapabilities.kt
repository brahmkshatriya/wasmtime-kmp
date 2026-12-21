package dev.brahmkshatriya.wasmtime

/** Exception indicating the host denied a guest network operation due to sandbox permissions. */
class WasmtimePermissionDeniedException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** Exception indicating a host network operation timed out. */
class WasmtimeTimeoutException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** Result of a bounded host receive/read/accept call used by cooperative Wasm/WASI I/O bridges. */
sealed interface WasmtimeReceiveResult<out T> {
    data class Value<out T>(val value: T) : WasmtimeReceiveResult<T>
    data object Closed : WasmtimeReceiveResult<Nothing>
    data object Timeout : WasmtimeReceiveResult<Nothing>
}

enum class WasmtimeWebSocketFrameType {
    Text,
    Binary,
    Close,
    Ping,
    Pong,
}

data class WasmtimeWebSocketFrame(
    val type: WasmtimeWebSocketFrameType,
    val data: ByteArray = ByteArray(0),
    val fin: Boolean = true,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is WasmtimeWebSocketFrame && type == other.type && fin == other.fin && data.contentEquals(other.data))

    override fun hashCode(): Int {
        var result = type.hashCode()
        result = 31 * result + fin.hashCode()
        result = 31 * result + data.contentHashCode()
        return result
    }
}

data class WasmtimeWebSocketConnectRequest(
    val url: String,
    val headers: List<WasmtimeHttpHeader> = emptyList(),
)

data class WasmtimeWebSocketConnectResponse(
    val session: WasmtimeWebSocketSession,
    val responseHeaders: List<WasmtimeHttpHeader> = emptyList(),
)

/** Host-owned live WebSocket session exposed to guest Ktor (`ktor-client-wasi`) clients. */
interface WasmtimeWebSocketSession {
    suspend fun send(frame: WasmtimeWebSocketFrame)

    suspend fun receive(timeoutMs: Long): WasmtimeReceiveResult<WasmtimeWebSocketFrame>

    suspend fun close(code: Short = 1000, reason: String = "")

    /** Best-effort non-suspending teardown invoked on synchronous extension close. */
    fun closeNow() {}
}

/** Host capability used when guest code opens a WebSocket via Ktor (`ktor-client-wasi`). */
fun interface WasmtimeWebSocketHandler {
    suspend fun connect(request: WasmtimeWebSocketConnectRequest): WasmtimeWebSocketConnectResponse
}

data class WasmtimeSocketAddress(
    val host: String,
    val port: Int,
)

data class WasmtimeUdpDatagram(
    val host: String,
    val port: Int,
    val data: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is WasmtimeUdpDatagram && host == other.host && port == other.port && data.contentEquals(other.data))

    override fun hashCode(): Int {
        var result = host.hashCode()
        result = 31 * result + port
        result = 31 * result + data.contentHashCode()
        return result
    }
}

/** Host-owned connected TCP socket exposed to guest Ktor (`ktor-network`) clients. */
interface WasmtimeTcpSocket {
    val localAddress: WasmtimeSocketAddress
    val remoteAddress: WasmtimeSocketAddress

    suspend fun read(maxBytes: Int, timeoutMs: Long): WasmtimeReceiveResult<ByteArray>

    suspend fun write(bytes: ByteArray)

    suspend fun close()

    fun closeNow() {}
}

/** Host-owned bound TCP server socket exposed to guest Ktor (`ktor-network`) servers. */
interface WasmtimeTcpServerSocket {
    val localAddress: WasmtimeSocketAddress

    suspend fun accept(timeoutMs: Long): WasmtimeReceiveResult<WasmtimeTcpSocket>

    suspend fun close()

    fun closeNow() {}
}

/** Host-owned bound or connected UDP datagram socket exposed to guest Ktor (`ktor-network`). */
interface WasmtimeUdpSocket {
    val localAddress: WasmtimeSocketAddress
    val remoteAddress: WasmtimeSocketAddress?

    suspend fun send(host: String, port: Int, data: ByteArray)

    suspend fun receive(timeoutMs: Long): WasmtimeReceiveResult<WasmtimeUdpDatagram>

    suspend fun close()

    fun closeNow() {}
}

/** Host capability used when guest code opens raw TCP or UDP sockets via Ktor (`ktor-network`). */
interface WasmtimeSocketHandler {
    suspend fun connectTcp(
        host: String,
        port: Int,
        timeoutMs: Long? = null,
        noDelay: Boolean = true,
        keepAlive: Boolean? = null,
    ): WasmtimeTcpSocket {
        throw UnsupportedOperationException("TCP sockets are not supported on this host")
    }

    suspend fun bindTcp(
        localHost: String,
        localPort: Int,
        backlog: Int = 511,
        reuseAddress: Boolean = false,
    ): WasmtimeTcpServerSocket {
        throw UnsupportedOperationException("TCP server bind is not supported on this host")
    }

    suspend fun bindUdp(
        localHost: String,
        localPort: Int,
        broadcast: Boolean = false,
        reuseAddress: Boolean = false,
    ): WasmtimeUdpSocket {
        throw UnsupportedOperationException("UDP sockets are not supported on this host")
    }

    suspend fun connectUdp(
        host: String,
        port: Int,
        localHost: String? = null,
        localPort: Int = 0,
        broadcast: Boolean = false,
        reuseAddress: Boolean = false,
    ): WasmtimeUdpSocket {
        throw UnsupportedOperationException("UDP sockets are not supported on this host")
    }
}
