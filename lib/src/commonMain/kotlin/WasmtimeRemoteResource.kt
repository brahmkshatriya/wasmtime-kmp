package dev.brahmkshatriya.wasmtime

import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

/** Reserved extension method used to address guest-owned resources. */
internal const val EXTENSION_RESOURCE_METHOD_ID: Int = Int.MIN_VALUE + 2

/** Standard operations used by the generic callback and pull-stream helpers. */
object WasmtimeRemoteResourceOperation {
    const val RELEASE: Int = -1
    const val CALL: Int = 1
    const val NEXT: Int = 2
}

/**
 * Opaque reference to behavior/state owned by a persistent Wasm extension instance.
 *
 * The payload is deliberately untyped so API adapters can put CBOR values on top without coupling the core
 * runtime to application models such as feeds or pages.
 */
@OptIn(ExperimentalAtomicApi::class)
class WasmtimeRemoteResource(
    private val transport: WasmtimeExtensionTransport,
    val handle: Long,
) {
    init {
        require(transport.supportsPersistentResources) {
            "this Wasmtime transport does not preserve guest resources across invocations"
        }
    }

    private val released = AtomicBoolean(false)

    suspend fun invoke(operation: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        check(!released.load()) { "remote resource has been released" }
        return transport.invoke(EXTENSION_RESOURCE_METHOD_ID, encodeRequest(operation, payload))
    }

    fun invokeSync(operation: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        check(!released.load()) { "remote resource has been released" }
        return transport.invokeSync(EXTENSION_RESOURCE_METHOD_ID, encodeRequest(operation, payload))
    }

    /** Releases the guest-side entry. Safe to call repeatedly. */
    suspend fun release() {
        if (!released.compareAndSet(false, true)) return
        withContext(NonCancellable) {
            transport.invoke(
                EXTENSION_RESOURCE_METHOD_ID,
                encodeRequest(WasmtimeRemoteResourceOperation.RELEASE, ByteArray(0)),
            )
        }
    }

    private fun encodeRequest(operation: Int, payload: ByteArray): ByteArray = ByteArray(12 + payload.size).also { out ->
        repeat(8) { index -> out[index] = (handle ushr (index * 8)).toByte() }
        out[8] = operation.toByte()
        out[9] = (operation ushr 8).toByte()
        out[10] = (operation ushr 16).toByte()
        out[11] = (operation ushr 24).toByte()
        payload.copyInto(out, 12)
    }
}

/** Host façade for a guest callback registered with `ExtensionRemoteResources.registerCallback`. */
class WasmtimeRemoteCallback(
    transport: WasmtimeExtensionTransport,
    handle: Long,
) {
    private val resource = WasmtimeRemoteResource(transport, handle)

    suspend fun invoke(payload: ByteArray = ByteArray(0)): ByteArray =
        resource.invoke(WasmtimeRemoteResourceOperation.CALL, payload)

    suspend fun release(): Unit = resource.release()
}

/** Host façade for a guest pull stream registered with `ExtensionRemoteResources.registerStream`. */
class WasmtimeRemoteStream(
    transport: WasmtimeExtensionTransport,
    handle: Long,
) {
    private val resource = WasmtimeRemoteResource(transport, handle)

    /** Returns the next item, or `null` when the guest reports end-of-stream. */
    suspend fun next(): ByteArray? {
        val response = resource.invoke(WasmtimeRemoteResourceOperation.NEXT)
        require(response.isNotEmpty()) { "invalid remote stream response" }
        return when (response[0].toInt()) {
            0 -> {
                require(response.size == 1) { "trailing bytes after remote stream end marker" }
                null
            }
            1 -> response.copyOfRange(1, response.size)
            else -> error("invalid remote stream state: ${response[0].toInt()}")
        }
    }

    /**
     * Exposes this pull stream as a cold [Flow]. Cancelling collection releases the guest resource.
     *
     * A stream resource is single-owner: collecting the returned flow consumes and then releases this handle.
     */
    fun asFlow(): Flow<ByteArray> = flow {
        try {
            while (true) {
                val item = next() ?: break
                emit(item)
            }
        } finally {
            release()
        }
    }

    suspend fun release(): Unit = resource.release()
}
