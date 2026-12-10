package dev.brahmkshatriya.wasmtime

/** Exception indicating the host denied a guest network operation due to sandbox permissions. */
public class WasmtimePermissionDeniedException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** Exception indicating a host network operation timed out. */
public class WasmtimeTimeoutException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** Result of a bounded host receive/read/accept call used by cooperative Wasm/WASI I/O bridges. */
public sealed interface WasmtimeReceiveResult<out T> {
    public data class Value<out T>(public val value: T) : WasmtimeReceiveResult<T>
    public data object Closed : WasmtimeReceiveResult<Nothing>
    public data object Timeout : WasmtimeReceiveResult<Nothing>
}

public enum class WasmtimeWebSocketFrameType {
    Text,
    Binary,
    Close,
    Ping,
    Pong,
}

public data class WasmtimeWebSocketFrame(
    public val type: WasmtimeWebSocketFrameType,
    public val data: ByteArray = ByteArray(0),
    public val fin: Boolean = true,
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

public data class WasmtimeWebSocketConnectRequest(
    public val url: String,
    public val headers: List<WasmtimeHttpHeader> = emptyList(),
)

public data class WasmtimeWebSocketConnectResponse(
    public val session: WasmtimeWebSocketSession,
    public val responseHeaders: List<WasmtimeHttpHeader> = emptyList(),
)

/** Host-owned live WebSocket session exposed to guest Ktor (`ktor-client-wasi`) clients. */
public interface WasmtimeWebSocketSession {
    public suspend fun send(frame: WasmtimeWebSocketFrame)

    public suspend fun receive(timeoutMs: Long): WasmtimeReceiveResult<WasmtimeWebSocketFrame>

    public suspend fun close(code: Short = 1000, reason: String = "")

    /** Best-effort non-suspending teardown invoked on synchronous extension close. */
    public fun closeNow() {}
}

/** Host capability used when guest code opens a WebSocket via Ktor (`ktor-client-wasi`). */
public fun interface WasmtimeWebSocketHandler {
    public suspend fun connect(request: WasmtimeWebSocketConnectRequest): WasmtimeWebSocketConnectResponse
}

public data class WasmtimeSocketAddress(
    public val host: String,
    public val port: Int,
)

public data class WasmtimeUdpDatagram(
    public val host: String,
    public val port: Int,
    public val data: ByteArray,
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
public interface WasmtimeTcpSocket {
    public val localAddress: WasmtimeSocketAddress
    public val remoteAddress: WasmtimeSocketAddress

    public suspend fun read(maxBytes: Int, timeoutMs: Long): WasmtimeReceiveResult<ByteArray>

    public suspend fun write(bytes: ByteArray)

    public suspend fun close()

    public fun closeNow() {}
}

/** Host-owned bound TCP server socket exposed to guest Ktor (`ktor-network`) servers. */
public interface WasmtimeTcpServerSocket {
    public val localAddress: WasmtimeSocketAddress

    public suspend fun accept(timeoutMs: Long): WasmtimeReceiveResult<WasmtimeTcpSocket>

    public suspend fun close()

    public fun closeNow() {}
}

/** Host-owned bound or connected UDP datagram socket exposed to guest Ktor (`ktor-network`). */
public interface WasmtimeUdpSocket {
    public val localAddress: WasmtimeSocketAddress
    public val remoteAddress: WasmtimeSocketAddress?

    public suspend fun send(host: String, port: Int, data: ByteArray)

    public suspend fun receive(timeoutMs: Long): WasmtimeReceiveResult<WasmtimeUdpDatagram>

    public suspend fun close()

    public fun closeNow() {}
}

/** Host capability used when guest code opens raw TCP or UDP sockets via Ktor (`ktor-network`). */
public interface WasmtimeSocketHandler {
    public suspend fun connectTcp(
        host: String,
        port: Int,
        timeoutMs: Long? = null,
        noDelay: Boolean = true,
        keepAlive: Boolean? = null,
    ): WasmtimeTcpSocket {
        throw UnsupportedOperationException("TCP sockets are not supported on this host")
    }

    public suspend fun bindTcp(
        localHost: String,
        localPort: Int,
        backlog: Int = 511,
        reuseAddress: Boolean = false,
    ): WasmtimeTcpServerSocket {
        throw UnsupportedOperationException("TCP server bind is not supported on this host")
    }

    public suspend fun bindUdp(
        localHost: String,
        localPort: Int,
        broadcast: Boolean = false,
        reuseAddress: Boolean = false,
    ): WasmtimeUdpSocket {
        throw UnsupportedOperationException("UDP sockets are not supported on this host")
    }

    public suspend fun connectUdp(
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
