@file:OptIn(
    ExperimentalWasmInterop::class,
    UnsafeWasmMemoryApi::class,
)

package dev.brahmkshatriya.wasmtime.extension

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlin.coroutines.startCoroutine
import kotlin.wasm.ExperimentalWasmInterop
import kotlin.wasm.WasmExport
import kotlin.wasm.unsafe.Pointer
import kotlin.wasm.unsafe.UnsafeWasmMemoryApi
import kotlin.wasm.unsafe.withScopedMemoryAllocator

private var registeredExtensionCall: WasmtimeExtensionCall? = null

/**
 * Registers the active [WasmtimeExtensionCall] dispatched by this Wasm instance's shared
 * `__wasmtime_extension_*` ABI exports.
 *
 * Host runtimes bundle `guest-runtime` once per instance; thin extension modules register their
 * call dispatcher from `main()` instead of duplicating the 11 `@WasmExport` entry points.
 */
fun registerWasmtimeExtensionCall(call: WasmtimeExtensionCall) {
    registeredExtensionCall = call
}

private fun activeExtensionCall(): WasmtimeExtensionCall =
    registeredExtensionCall ?: error(
        "No WasmtimeExtensionCall registered in guest-runtime; call registerWasmtimeExtensionCall(...) from main()"
    )

@Suppress("unused")
@WasmExport("__wasmtime_extension_argument_prepare")
internal fun wasmtimeRuntimeExtensionArgumentPrepare(length: Int, unused: Int): Int =
    activeExtensionCall().prepareArguments(length)

@Suppress("unused")
@WasmExport("__wasmtime_extension_argument_window")
internal fun wasmtimeRuntimeExtensionArgumentWindow(chunkLength: Int, unused: Int): Int =
    activeExtensionCall().prepareArgumentWindow(chunkLength)

@WasmExport("__wasmtime_extension_argument_commit")
internal fun wasmtimeRuntimeExtensionArgumentCommit(offset: Int, chunkLength: Int): Int =
    activeExtensionCall().commitArgumentWindow(offset, chunkLength)

@Suppress("unused")
@WasmExport("__wasmtime_extension_start")
internal fun wasmtimeRuntimeExtensionStart(methodId: Int, unused: Int): Int =
    activeExtensionCall().start(methodId)

@Suppress("unused")
@WasmExport("__wasmtime_extension_poll")
internal fun wasmtimeRuntimeExtensionPoll(elapsedMillis: Int, unused: Int): Int =
    activeExtensionCall().poll(elapsedMillis)

@Suppress("unused")
@WasmExport("__wasmtime_extension_next_wake_millis")
internal fun wasmtimeRuntimeExtensionNextWakeMillis(unused1: Int, unused2: Int): Int =
    activeExtensionCall().nextWakeMillis()

@Suppress("unused")
@WasmExport("__wasmtime_extension_cancel")
internal fun wasmtimeRuntimeExtensionCancel(unused1: Int, unused2: Int): Int =
    activeExtensionCall().cancel()

@Suppress("unused")
@WasmExport("__wasmtime_extension_result_length")
internal fun wasmtimeRuntimeExtensionResultLength(unused1: Int, unused2: Int): Int =
    activeExtensionCall().resultLength()

@WasmExport("__wasmtime_extension_result_window")
internal fun wasmtimeRuntimeExtensionResultWindow(offset: Int, chunkLength: Int): Int =
    activeExtensionCall().resultWindow(offset, chunkLength)

@Suppress("unused")
@WasmExport("__wasmtime_extension_error_length")
internal fun wasmtimeRuntimeExtensionErrorLength(unused1: Int, unused2: Int): Int =
    activeExtensionCall().errorLength()

@WasmExport("__wasmtime_extension_error_window")
internal fun wasmtimeRuntimeExtensionErrorWindow(offset: Int, chunkLength: Int): Int =
    activeExtensionCall().errorWindow(offset, chunkLength)

/** Guest-side coroutine state machine used by generated Wasmtime extension adapters. */
class WasmtimeExtensionCall(
    private val execute: suspend (methodId: Int, arguments: ByteArray) -> WasmtimeExtensionExecution,
) {
    private val dispatcher = ExtensionDispatcher()
    private val transferWindow = PersistentLinearWindow()

    private var state: Int = IDLE
    private var operation: CompletableJob? = null
    private var argumentBytes: ByteArray = ByteArray(0)
    private var argumentWindowPtr: Int = 0
    private var argumentWindowCapacity: Int = 0
    private var pendingResult: ByteArray = ByteArray(0)
    private var resultBytes: ByteArray = ByteArray(0)
    private var errorBytes: ByteArray = ByteArray(0)

    /** Allocates the host-to-guest argument payload for the next call. */
    fun prepareArguments(length: Int): Int {
        if (state == PENDING || length < 0) return -1
        transferWindow.release()
        argumentBytes = ByteArray(length)
        argumentWindowPtr = 0
        argumentWindowCapacity = 0
        return 0
    }

    /**
     * Reserves a linear-memory transfer window of [chunkLength] bytes for bulk argument copying
     * from the host, returning the linear-memory byte address or `-1` on failure.
     */
    fun prepareArgumentWindow(chunkLength: Int): Int {
        if (state == PENDING || chunkLength < 0 || chunkLength > argumentBytes.size) return -1
        if (chunkLength == 0) {
            argumentWindowPtr = 0
            argumentWindowCapacity = 0
            return 0
        }
        val ptr = transferWindow.allocate(chunkLength).address.toInt()
        argumentWindowPtr = ptr
        argumentWindowCapacity = chunkLength
        return ptr
    }

    /**
     * Commits [chunkLength] bytes written by the host into the window returned by
     * [prepareArgumentWindow] into [argumentBytes] starting at [offset].
     */
    fun commitArgumentWindow(offset: Int, chunkLength: Int): Int {
        if (state == PENDING || offset < 0 || chunkLength < 0) return -1
        if (chunkLength > argumentWindowCapacity || offset > argumentBytes.size - chunkLength) return -1
        if (chunkLength > 0) {
            copyPointerToBytes(Pointer(argumentWindowPtr.toUInt()), argumentBytes, offset, chunkLength)
        }
        return 0
    }

    /** Starts [methodId] unless another operation is already pending. */
    fun start(methodId: Int): Int {
        if (state == PENDING) return PENDING

        transferWindow.release()
        operation?.cancel()
        operation = null
        dispatcher.reset()
        pendingResult = ByteArray(0)
        resultBytes = ByteArray(0)
        errorBytes = ByteArray(0)
        state = PENDING
        val arguments = argumentBytes
        argumentBytes = ByteArray(0)

        val job = Job()
        operation = job
        val completion = object : Continuation<Unit> {
            override val context: CoroutineContext = dispatcher + job

            override fun resumeWith(result: Result<Unit>) {
                if (result.isFailure && state == PENDING) {
                    errorBytes = WasmtimeExtensionExecution.failure(
                        type = "RuntimeFailure",
                        message = "guest coroutine failed outside the extension adapter",
                    ).payload
                    state = FAILURE
                }
                job.complete()
            }
        }
        suspend {
            val execution = execute(methodId, arguments)
            when (execution.state) {
                SUCCESS -> {
                    pendingResult = execution.payload
                    resultBytes = execution.payload
                    state = SUCCESS
                }
                FAILURE -> {
                    errorBytes = execution.payload
                    state = FAILURE
                }
                CANCELLED -> {
                    errorBytes = execution.payload
                    state = CANCELLED
                }
                else -> {
                    errorBytes = WasmtimeExtensionExecution.failure(
                        type = "ProtocolError",
                        message = "invalid extension execution state: ${execution.state}",
                    ).payload
                    state = FAILURE
                }
            }
        }.startCoroutine(completion)

        dispatcher.runReady()
        return state
    }

    /** Advances guest virtual time by [elapsedMillis], runs ready coroutines, and returns the current state. */
    fun poll(elapsedMillis: Int): Int {
        if (state != PENDING) return state
        dispatcher.advance(elapsedMillis.coerceAtLeast(0))
        return state
    }

    fun nextWakeMillis(): Int = if (state == PENDING) dispatcher.nextWakeMillis() else 0

    fun cancel(): Int {
        if (state == PENDING) {
            operation?.cancel(CancellationException("host cancelled extension call"))
            dispatcher.runReady()
            if (state == PENDING) {
                operation = null
                dispatcher.reset()
                pendingResult = ByteArray(0)
                resultBytes = ByteArray(0)
                errorBytes = WasmtimeExtensionExecution.cancelled(
                    message = "host cancelled extension call",
                ).payload
                state = CANCELLED
            }
        }
        return state
    }

    fun resultLength(): Int = if (state == SUCCESS) resultBytes.size else -1

    /** Copies `[offset, offset + chunkLength)` of [resultBytes] into linear memory and returns its pointer. */
    fun resultWindow(offset: Int, chunkLength: Int): Int {
        if (state != SUCCESS || offset < 0 || chunkLength < 0 || offset > resultBytes.size - chunkLength) return -1
        if (chunkLength == 0) return 0
        val ptr = transferWindow.allocate(chunkLength)
        copyBytesToPointer(resultBytes, offset, ptr, chunkLength)
        return ptr.address.toInt()
    }

    fun errorLength(): Int = if (state == FAILURE || state == CANCELLED) errorBytes.size else 0

    /** Copies `[offset, offset + chunkLength)` of [errorBytes] into linear memory and returns its pointer. */
    fun errorWindow(offset: Int, chunkLength: Int): Int {
        if ((state != FAILURE && state != CANCELLED) || offset < 0 || chunkLength < 0 || offset > errorBytes.size - chunkLength) {
            return -1
        }
        if (chunkLength == 0) return 0
        val ptr = transferWindow.allocate(chunkLength)
        copyBytesToPointer(errorBytes, offset, ptr, chunkLength)
        return ptr.address.toInt()
    }

    /**
     * Keeps a linear-memory transfer buffer genuinely allocated in Kotlin/Wasm's `FreeListAllocator`
     * across `@WasmExport` boundaries so `onExportedFunctionExit` hooks (such as `kotlinx.coroutines`'s
     * WASI `runEventLoop`) cannot reclaim and overwrite the window before the host reads or writes it.
     */
    private class PersistentLinearWindow {
        private var pointer: Pointer = Pointer(0u)
        private var capacity: Int = 0
        private var releaseContinuation: Continuation<Unit>? = null

        fun allocate(size: Int): Pointer {
            require(size > 0) { "linear transfer window size must be positive: $size" }
            if (releaseContinuation != null && size <= capacity) {
                return pointer
            }
            release()
            var allocated = Pointer(0u)
            val hold: suspend () -> Unit = {
                withScopedMemoryAllocator { allocator ->
                    allocated = allocator.allocate(size)
                    suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                        releaseContinuation = continuation
                        COROUTINE_SUSPENDED
                    }
                }
            }
            hold.startCoroutine(NoopContinuation)
            check(releaseContinuation != null && allocated.address != 0u) {
                "failed to retain linear memory window of $size bytes"
            }
            pointer = allocated
            capacity = size
            return allocated
        }

        fun release() {
            val continuation = releaseContinuation ?: return
            releaseContinuation = null
            pointer = Pointer(0u)
            capacity = 0
            continuation.resume(Unit)
        }

        private object NoopContinuation : Continuation<Unit> {
            override val context: CoroutineContext = EmptyCoroutineContext
            override fun resumeWith(result: Result<Unit>) {
                result.getOrThrow()
            }
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    private class ExtensionDispatcher : CoroutineDispatcher(), Delay {
        private val ready = ArrayDeque<Runnable>()
        private val scheduled = mutableListOf<ScheduledTask>()
        private var virtualTimeMillis = 0L

        override fun dispatch(context: CoroutineContext, block: Runnable) { ready.addLast(block) }

        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
            val task = schedule(timeMillis) { continuation.resume(Unit) { _, _, _ -> } }
            continuation.invokeOnCancellation { task.dispose() }
        }

        override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle =
            schedule(timeMillis) { block.run() }

        fun reset() {
            ready.clear()
            scheduled.clear()
            virtualTimeMillis = 0L
        }

        fun runReady() {
            while (ready.isNotEmpty()) ready.removeFirst().run()
        }

        fun advance(elapsedMillis: Int) {
            val safeElapsed = elapsedMillis.coerceAtLeast(0).toLong()
            virtualTimeMillis = addMillisSaturated(virtualTimeMillis, safeElapsed)
            if (scheduled.isNotEmpty()) {
                val due = scheduled.filter { !it.disposed && it.dueAtMillis <= virtualTimeMillis }
                scheduled.removeAll { it.disposed || it.dueAtMillis <= virtualTimeMillis }
                due.forEach { task -> if (!task.disposed) task.action() }
            }
            runReady()
        }

        fun nextWakeMillis(): Int {
            if (ready.isNotEmpty()) return 0
            scheduled.removeAll { it.disposed }
            val dueAt = scheduled.minOfOrNull { it.dueAtMillis } ?: return -1
            return (dueAt - virtualTimeMillis).coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

        private fun schedule(delayMillis: Long, action: () -> Unit): ScheduledTask {
            val safeDelay = delayMillis.coerceAtLeast(0L)
            return ScheduledTask(addMillisSaturated(virtualTimeMillis, safeDelay), action).also(scheduled::add)
        }

        private fun addMillisSaturated(base: Long, delta: Long): Long =
            if (delta > Long.MAX_VALUE - base) Long.MAX_VALUE else base + delta
    }

    private class ScheduledTask(val dueAtMillis: Long, val action: () -> Unit) : DisposableHandle {
        var disposed: Boolean = false
            private set
        override fun dispose() { disposed = true }
    }

    companion object {
        const val PENDING: Int = 0
        const val SUCCESS: Int = 1
        const val FAILURE: Int = 2
        const val CANCELLED: Int = 3
        private const val IDLE: Int = -1
    }
}


/** Plain cross-module completion value returned by generated extension adapters. */
class WasmtimeExtensionExecution private constructor(
    val state: Int,
    val payload: ByteArray,
) {
    companion object {
        fun success(bytes: ByteArray): WasmtimeExtensionExecution =
            WasmtimeExtensionExecution(WasmtimeExtensionCall.SUCCESS, bytes)

        fun failure(
            type: String,
            message: String,
            stack: String = "",
        ): WasmtimeExtensionExecution = WasmtimeExtensionExecution(
            WasmtimeExtensionCall.FAILURE,
            encodeFailurePayload(type, message, stack),
        )

        fun cancelled(
            type: String = "CancellationException",
            message: String = "extension call cancelled",
            stack: String = "",
        ): WasmtimeExtensionExecution = WasmtimeExtensionExecution(
            WasmtimeExtensionCall.CANCELLED,
            encodeFailurePayload(type, message, stack),
        )
    }
}

private fun encodeFailurePayload(type: String, message: String, stack: String): ByteArray {
    val fields = listOf(type, message, stack).map(String::encodeToByteArray)
    val output = ByteArray(4 + fields.sumOf { 4 + it.size })
    output[0] = 'W'.code.toByte()
    output[1] = 'E'.code.toByte()
    output[2] = 'X'.code.toByte()
    output[3] = 1
    var offset = 4
    for (field in fields) {
        val size = field.size
        output[offset++] = size.toByte()
        output[offset++] = (size ushr 8).toByte()
        output[offset++] = (size ushr 16).toByte()
        output[offset++] = (size ushr 24).toByte()
        field.copyInto(output, offset)
        offset += size
    }
    return output
}

@OptIn(UnsafeWasmMemoryApi::class)
internal fun copyBytesToPointer(source: ByteArray, sourceOffset: Int, target: Pointer, length: Int) {
    var copied = 0
    val wordLimit = length and 7.inv()
    while (copied < wordLimit) {
        val i = sourceOffset + copied
        val word = (source[i].toLong() and 0xffL) or
            ((source[i + 1].toLong() and 0xffL) shl 8) or
            ((source[i + 2].toLong() and 0xffL) shl 16) or
            ((source[i + 3].toLong() and 0xffL) shl 24) or
            ((source[i + 4].toLong() and 0xffL) shl 32) or
            ((source[i + 5].toLong() and 0xffL) shl 40) or
            ((source[i + 6].toLong() and 0xffL) shl 48) or
            ((source[i + 7].toLong() and 0xffL) shl 56)
        (target + copied).storeLong(word)
        copied += 8
    }
    while (copied < length) {
        (target + copied).storeByte(source[sourceOffset + copied])
        copied++
    }
}

@OptIn(UnsafeWasmMemoryApi::class)
internal fun copyPointerToBytes(source: Pointer, target: ByteArray, targetOffset: Int, length: Int) {
    var copied = 0
    val wordLimit = length and 7.inv()
    while (copied < wordLimit) {
        val word = (source + copied).loadLong()
        val i = targetOffset + copied
        target[i] = word.toByte()
        target[i + 1] = (word ushr 8).toByte()
        target[i + 2] = (word ushr 16).toByte()
        target[i + 3] = (word ushr 24).toByte()
        target[i + 4] = (word ushr 32).toByte()
        target[i + 5] = (word ushr 40).toByte()
        target[i + 6] = (word ushr 48).toByte()
        target[i + 7] = (word ushr 56).toByte()
        copied += 8
    }
    while (copied < length) {
        target[targetOffset + copied] = (source + copied).loadByte()
        copied++
    }
}
