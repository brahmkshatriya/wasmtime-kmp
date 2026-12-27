package dev.brahmkshatriya.wasmtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * Transport used by generated host-side contract proxies.
 *
 * Most applications create one with [createWasmtimeExtensionTransport] and pass it to the generated
 * `<Contract>WasmtimeProxy`. The generated proxy owns method IDs and serialization; application code only
 * supplies Wasm bytes, runtime modules, limits, and explicit host capabilities.
 *
 * [invoke] is suspend because a guest contract method may suspend on guest timers or asynchronous host calls.
 */
interface WasmtimeExtensionTransport {
    /** Whether repeated calls address the same live guest instance and may therefore use resource handles. */
    val supportsPersistentResources: Boolean get() = false

    /** Invokes one generated contract method with its serialized argument payload. */
    suspend fun invoke(methodId: Int, arguments: ByteArray = ByteArray(0)): ByteArray

    /**
     * Invokes a contract member that is declared non-suspending.
     *
     * The guest implementation must complete without suspending. Transports that cannot provide a
     * synchronous execution path (for example an isolated browser worker) may reject this operation.
     */
    fun invokeSync(methodId: Int, arguments: ByteArray = ByteArray(0)): ByteArray =
        error("Synchronous extension invocation is not supported by this transport")

    /**
     * Temporarily pauses execution-deadline enforcement for active and subsequent calls on this
     * transport (for example while awaiting interactive user input). Close the returned handle
     * to resume the deadline. Transports without a pauseable deadline return `null`.
     */
    fun pauseExecutionDeadline(): AutoCloseable? = null

    /** Releases any reusable Wasm instance owned by this transport. */
    fun close() {}
}

/** Structured exception reconstructed from a failure thrown inside the guest extension. */
class WasmtimeExtensionException(
    val remoteType: String,
    message: String,
    val guestStackTrace: String? = null,
) : RuntimeException(message)

internal interface WasmtimeServiceAwareTransport : WasmtimeExtensionTransport {
    suspend fun closeHostServices()
}

/**
 * Creates a transport for a generated Wasmtime contract proxy.
 *
 * This is the recommended high-level host API for third-party extensions. The SDK owns the fixed wire ABI,
 * method IDs, instance lifecycle, cancellation, and browser worker isolation. Callers provide only the root
 * extension bytes, generated shared [runtime], [limits], and explicitly granted capabilities.
 *
 * ```kotlin
 * val transport = createWasmtimeExtensionTransport(
 *     wasm = extensionBytes,
 *     runtime = runtime,
 *     services = WasmtimeHostServices(
 *         http = httpCapability,
 *         storage = WasmtimeStorage(pluginDataDir),
 *     ),
 * )
 * val plugin = PluginWasmtimeProxy(transport)
 * val value = plugin.load()
 * ```
 *
 * On browser/WasmJS this path executes the untrusted extension in a dedicated worker so
 * [WasmtimeLimits.maxExecutionMillis] can terminate runaway synchronous Wasm.
 *
 * @param maxResultBytes maximum serialized contract result/error size, or `0` to accept only empty results.
 * @throws IllegalArgumentException when input modules or [maxResultBytes] violate the configured limits.
 */
fun createWasmtimeExtensionTransport(
    wasm: ByteArray,
    limits: WasmtimeLimits = WasmtimeLimits(),
    services: WasmtimeHostServices = WasmtimeHostServices(),
    runtime: WasmtimeRuntime? = null,
    manifest: WasmtimeExtensionManifest? = null,
    maxArgumentBytes: Int = limits.maxHostCallBytes,
    maxResultBytes: Int = 16 * 1024 * 1024,
): WasmtimeExtensionTransport {
    require(wasm.isNotEmpty()) { "wasm must not be empty" }
    require(limits.maxModuleBytes == 0 || wasm.size <= limits.maxModuleBytes) {
        "wasm module is too large: ${wasm.size} > ${limits.maxModuleBytes} bytes"
    }
    validateRuntimeModuleSizes(limits, runtime)
    require(maxArgumentBytes >= 0) { "maxArgumentBytes must be >= 0" }
    require(maxResultBytes >= 0) { "maxResultBytes must be >= 0" }
    val router = services.createServiceRouter(manifest?.id)
    createPlatformWasmtimeExtensionTransport(
        wasm = wasm,
        limits = limits,
        httpHandler = router,
        storage = services.effectiveStorage(),
        runtime = runtime,
        maxArgumentBytes = maxArgumentBytes,
        maxResultBytes = maxResultBytes,
    )?.let { platformTransport ->
        return object : WasmtimeServiceAwareTransport, WasmtimeExtensionTransport by platformTransport {
            override suspend fun closeHostServices() {
                router?.closeAll()
            }

            override fun close() {
                try {
                    router?.closeSync()
                } finally {
                    platformTransport.close()
                }
            }
        }
    }

    return createLocalExtensionTransport(
        wasm = wasm,
        limits = limits,
        httpHandler = router,
        router = router,
        storage = services.effectiveStorage(),
        runtime = runtime,
        manifest = manifest,
        services = services,
        maxArgumentBytes = maxArgumentBytes,
        maxResultBytes = maxResultBytes,
    )
}

/**
 * Creates a raw local [WasmtimeExtensionTransport] that forwards all host capability calls
 * (HTTP, WebSockets, sockets, remote resources, logs) directly to [httpHandler] without wrapping
 * them in an in-process [WasmtimeHostServices] router. Intended for out-of-process worker hosts.
 */
fun createRawWasmtimeExtensionTransport(
    wasm: ByteArray,
    limits: WasmtimeLimits = WasmtimeLimits(),
    httpHandler: WasmtimeHttpHandler? = null,
    storage: WasmtimeStorage? = null,
    runtime: WasmtimeRuntime? = null,
    maxArgumentBytes: Int = limits.maxHostCallBytes,
    maxResultBytes: Int = 16 * 1024 * 1024,
): WasmtimeExtensionTransport {
    require(wasm.isNotEmpty()) { "wasm must not be empty" }
    require(limits.maxModuleBytes == 0 || wasm.size <= limits.maxModuleBytes) {
        "wasm module is too large: ${wasm.size} > ${limits.maxModuleBytes} bytes"
    }
    validateRuntimeModuleSizes(limits, runtime)
    require(maxArgumentBytes >= 0) { "maxArgumentBytes must be >= 0" }
    require(maxResultBytes >= 0) { "maxResultBytes must be >= 0" }
    return createLocalExtensionTransport(
        wasm = wasm,
        limits = limits,
        httpHandler = httpHandler,
        router = null,
        storage = storage,
        runtime = runtime,
        manifest = null,
        services = WasmtimeHostServices(),
        maxArgumentBytes = maxArgumentBytes,
        maxResultBytes = maxResultBytes,
    )
}

private fun createLocalExtensionTransport(
    wasm: ByteArray,
    limits: WasmtimeLimits,
    httpHandler: WasmtimeHttpHandler?,
    router: WasmtimeHostServiceRouter?,
    storage: WasmtimeStorage?,
    runtime: WasmtimeRuntime?,
    manifest: WasmtimeExtensionManifest?,
    services: WasmtimeHostServices,
    maxArgumentBytes: Int,
    maxResultBytes: Int,
): WasmtimeExtensionTransport {
    val instance = Wasmtime.load(
        wasm = wasm,
        limits = limits,
        httpHandler = httpHandler,
        storage = storage,
        runtime = runtime,
    )
    try {
        instance.ensureExtensionStarted()
    } catch (failure: Throwable) {
        try {
            router?.closeSync()
        } finally {
            instance.close()
        }
        throw failure
    }
    return LocalWasmtimeExtensionTransport(
        instance = instance,
        router = router,
        manifest = manifest,
        services = services,
        limits = limits,
        maxArgumentBytes = maxArgumentBytes,
        maxResultBytes = maxResultBytes,
    )
}

private class LocalWasmtimeExtensionTransport(
    private val instance: WasmtimeInstance,
    private val router: WasmtimeHostServiceRouter?,
    private val manifest: WasmtimeExtensionManifest?,
    private val services: WasmtimeHostServices,
    private val limits: WasmtimeLimits,
    private val maxArgumentBytes: Int,
    private val maxResultBytes: Int,
) : WasmtimeServiceAwareTransport {
    private val callGate = Mutex()
    private val executionDeadline = PauseableExecutionDeadline { paused ->
        instance.setExecutionDeadlinePaused(paused)
    }
    override val supportsPersistentResources: Boolean = true

    override suspend fun invoke(methodId: Int, arguments: ByteArray): ByteArray =
        withContext(Dispatchers.Default) {
            callGate.withLock {
                invokeLocked(methodId, arguments)
            }
        }

    private suspend fun invokeLocked(methodId: Int, arguments: ByteArray): ByteArray {
        services.logger?.log(
            WasmtimeExtensionLogEvent(
                manifest?.id,
                WasmtimeExtensionLogEvent.Level.Debug,
                "Calling extension method $methodId (${arguments.size} argument bytes)",
            )
        )
        try {
            val result = executeExtensionCall(methodId, arguments)
            services.logger?.log(
                WasmtimeExtensionLogEvent(
                    manifest?.id,
                    WasmtimeExtensionLogEvent.Level.Debug,
                    "Extension method $methodId completed (${result.size} result bytes)",
                )
            )
            return result
        } catch (failure: Throwable) {
            services.logger?.log(
                WasmtimeExtensionLogEvent(
                    manifest?.id,
                    WasmtimeExtensionLogEvent.Level.Error,
                    "Extension method $methodId failed",
                    failure,
                )
            )
            throw failure
        }
    }

    private suspend fun executeExtensionCall(methodId: Int, arguments: ByteArray): ByteArray =
        if (limits.maxExecutionMillis > 0) {
            executionDeadline.withDeadline(limits.maxExecutionMillis.milliseconds) {
                instance.callExtension(methodId, arguments, maxArgumentBytes, maxResultBytes)
            }
        } else {
            instance.callExtension(methodId, arguments, maxArgumentBytes, maxResultBytes)
        }

    override fun pauseExecutionDeadline(): AutoCloseable = executionDeadline.pause()

    override fun invokeSync(methodId: Int, arguments: ByteArray): ByteArray {
        check(callGate.tryLock()) {
            "extension transport is busy; a synchronous call cannot wait for another invocation"
        }
        try {
            services.logger?.log(
                WasmtimeExtensionLogEvent(
                    manifest?.id,
                    WasmtimeExtensionLogEvent.Level.Debug,
                    "Calling synchronous extension method $methodId (${arguments.size} argument bytes)",
                )
            )
            return instance.callExtensionSync(methodId, arguments, maxArgumentBytes, maxResultBytes)
        } finally {
            callGate.unlock()
        }
    }

    override suspend fun closeHostServices() {
        router?.closeAll()
    }

    override fun close() {
        try {
            router?.closeSync()
        } finally {
            instance.close()
        }
    }
}

@OptIn(ExperimentalAtomicApi::class)
internal class PauseableExecutionDeadline(
    private val onPauseStateChanged: (Boolean) -> Unit = {},
) {
    private val stateLock = AtomicInt(0)
    private var pauseDepth: Int = 0
    private val activeBudgets = mutableListOf<ActiveBudget>()

    fun pause(): AutoCloseable {
        withStateLock {
            val enteredPause = pauseDepth == 0
            pauseDepth++
            if (enteredPause) {
                activeBudgets.forEach(ActiveBudget::pauseLocked)
                onPauseStateChanged(true)
            }
        }
        val released = AtomicInt(0)
        return AutoCloseable {
            if (!released.compareAndSet(0, 1)) return@AutoCloseable
            withStateLock {
                if (pauseDepth <= 0) return@withStateLock
                pauseDepth--
                if (pauseDepth == 0) {
                    activeBudgets.forEach(ActiveBudget::resumeLocked)
                    onPauseStateChanged(false)
                }
            }
        }
    }

    suspend fun <T> withDeadline(budget: Duration, block: suspend () -> T): T {
        if (budget <= Duration.ZERO) return block()
        val tracker = ActiveBudget(budget)
        withStateLock {
            if (pauseDepth > 0) tracker.runningSince = null
            activeBudgets.add(tracker)
        }
        return try {
            runWithWatchdog(budget, tracker, block)
        } finally {
            withStateLock { activeBudgets.remove(tracker) }
        }
    }

    private suspend fun <T> runWithWatchdog(
        budget: Duration,
        tracker: ActiveBudget,
        block: suspend () -> T,
    ): T = coroutineScope {
        val expired = AtomicInt(0)
        val work = async(start = CoroutineStart.UNDISPATCHED) { block() }
        if (work.isCompleted) return@coroutineScope work.await()
        val watchdog = launch(start = CoroutineStart.UNDISPATCHED) {
            watchBudget(tracker)
            expired.store(1)
            work.cancel(DeadlineExpiredCancellation(budget))
        }
        try {
            work.await()
        } catch (cancelled: CancellationException) {
            if (expired.load() != 0 && currentCoroutineContext().isActive) {
                throw WasmtimeTimeoutException("Wasmtime execution deadline exceeded after $budget")
            }
            throw cancelled
        } finally {
            watchdog.cancel()
        }
    }

    private suspend fun watchBudget(tracker: ActiveBudget) {
        while (true) {
            val (remaining, wakeup) = withStateLock { tracker.snapshotLocked() }
            if (remaining == null) {
                wakeup.await()
                continue
            }
            if (remaining <= Duration.ZERO) return
            withTimeoutOrNull(remaining) { wakeup.await() }
        }
    }

    private inline fun <T> withStateLock(block: () -> T): T {
        while (!stateLock.compareAndSet(0, 1)) {
            // Critical sections touch only in-memory counters and deferred signals.
        }
        try {
            return block()
        } finally {
            stateLock.store(0)
        }
    }

    private class DeadlineExpiredCancellation(budget: Duration) :
        CancellationException("Wasmtime execution deadline exceeded after $budget")

    private class ActiveBudget(
        var remaining: Duration,
    ) {
        var runningSince: TimeSource.Monotonic.ValueTimeMark? = TimeSource.Monotonic.markNow()
        var wakeup: CompletableDeferred<Unit> = CompletableDeferred()

        fun pauseLocked() {
            val started = runningSince ?: return
            remaining -= started.elapsedNow()
            runningSince = null
            signalLocked()
        }

        fun resumeLocked() {
            if (runningSince != null) return
            runningSince = TimeSource.Monotonic.markNow()
            signalLocked()
        }

        fun snapshotLocked(): Pair<Duration?, CompletableDeferred<Unit>> {
            val started = runningSince ?: return null to wakeup
            return (remaining - started.elapsedNow()) to wakeup
        }

        private fun signalLocked() {
            val previous = wakeup
            wakeup = CompletableDeferred()
            previous.complete(Unit)
        }
    }
}

internal expect fun createPlatformWasmtimeExtensionTransport(
    wasm: ByteArray,
    limits: WasmtimeLimits,
    httpHandler: WasmtimeHttpHandler?,
    storage: WasmtimeStorage?,
    runtime: WasmtimeRuntime?,
    maxArgumentBytes: Int,
    maxResultBytes: Int,
): WasmtimeExtensionTransport?

/**
 * Invokes one generated extension method through wasmtime-kmp's fixed async ABI.
 *
 * Generated proxies call this indirectly through [WasmtimeExtensionTransport]; normal application code should
 * not need method IDs. Cancellation of the calling coroutine is propagated to the guest operation.
 *
 * @param methodId deterministic method ID generated from the configured contract.
 * @param maxResultBytes maximum returned result or error payload size.
 * @throws IllegalArgumentException if the guest reports an invalid/oversized payload.
 * @throws CancellationException if the guest operation is cancelled.
 */
suspend fun WasmtimeInstance.callExtension(
    methodId: Int,
    arguments: ByteArray = ByteArray(0),
    maxArgumentBytes: Int = WasmtimeLimits().maxHostCallBytes,
    maxResultBytes: Int = 16 * 1024 * 1024,
): ByteArray {
    require(maxArgumentBytes >= 0) { "maxArgumentBytes must be >= 0" }
    require(maxArgumentBytes == 0 || arguments.size <= maxArgumentBytes) {
        "extension argument payload is too large: ${arguments.size} > $maxArgumentBytes bytes"
    }
    require(maxResultBytes >= 0) { "maxResultBytes must be >= 0" }

    ensureExtensionStarted()
    val memory = memory("memory")
    val prepareArguments = functionI32(ExtensionProtocol.ARGUMENT_PREPARE)
    val argumentWindow = functionI32(ExtensionProtocol.ARGUMENT_WINDOW)
    val argumentCommit = functionI32(ExtensionProtocol.ARGUMENT_COMMIT)
    val start = functionI32(ExtensionProtocol.START)
    val poll = functionI32(ExtensionProtocol.POLL)
    val nextWakeMillis = functionI32(ExtensionProtocol.NEXT_WAKE_MILLIS)
    val cancel = functionI32(ExtensionProtocol.CANCEL)
    val resultLength = functionI32(ExtensionProtocol.RESULT_LENGTH)
    val resultWindow = functionI32(ExtensionProtocol.RESULT_WINDOW)
    val errorLength = functionI32(ExtensionProtocol.ERROR_LENGTH)
    val errorWindow = functionI32(ExtensionProtocol.ERROR_WINDOW)

    writeExtensionArguments(memory, prepareArguments, argumentWindow, argumentCommit, arguments)

    var state = ExtensionProtocol.PENDING
    try {
        state = start.invokeAsync(methodId, 0)
        var elapsedFromLastPoll = TimeSource.Monotonic.markNow()

        while (state == ExtensionProtocol.PENDING) {
            when (val wakeMillis = nextWakeMillis(0, 0)) {
                0 -> yield()
                in 1..Int.MAX_VALUE -> delay(wakeMillis.milliseconds)
                else -> delay(1.milliseconds)
            }

            val elapsedMillis = elapsedFromLastPoll.elapsedNow().inWholeMilliseconds
                .coerceIn(0L, Int.MAX_VALUE.toLong())
                .toInt()
            state = poll.invokeAsync(elapsedMillis, 0)
            elapsedFromLastPoll = TimeSource.Monotonic.markNow()
        }

        return when (state) {
            ExtensionProtocol.SUCCESS ->
                readExtensionBytes(memory, resultLength, resultWindow, maxResultBytes, "result")

            ExtensionProtocol.FAILURE -> {
                val bytes = readExtensionBytes(memory, errorLength, errorWindow, maxResultBytes, "error")
                throw decodeExtensionFailure(bytes)
            }

            ExtensionProtocol.CANCELLED -> {
                val bytes = readExtensionBytes(memory, errorLength, errorWindow, maxResultBytes, "error")
                val failure = decodeExtensionFailure(bytes)
                throw CancellationException("extension call cancelled: ${failure.message}")
            }

            else -> error("invalid extension call state: $state")
        }
    } finally {
        if (state == ExtensionProtocol.PENDING) {
            try {
                withContext(NonCancellable) {
                    cancel.invokeAsync(0, 0)
                }
            } catch (_: Throwable) {
            }
        }
    }
}

/**
 * Invokes a generated non-suspending extension method through the fixed extension ABI.
 *
 * If the guest method suspends for any reason, the call is cancelled and rejected. This keeps a Kotlin
 * non-suspending contract member non-blocking and prevents hidden coroutine/event-loop pumping.
 */
fun WasmtimeInstance.callExtensionSync(
    methodId: Int,
    arguments: ByteArray = ByteArray(0),
    maxArgumentBytes: Int = WasmtimeLimits().maxHostCallBytes,
    maxResultBytes: Int = 16 * 1024 * 1024,
): ByteArray {
    require(maxArgumentBytes >= 0) { "maxArgumentBytes must be >= 0" }
    require(maxArgumentBytes == 0 || arguments.size <= maxArgumentBytes) {
        "extension argument payload is too large: ${arguments.size} > $maxArgumentBytes bytes"
    }
    require(maxResultBytes >= 0) { "maxResultBytes must be >= 0" }

    ensureExtensionStarted()
    val memory = memory("memory")
    val prepareArguments = functionI32(ExtensionProtocol.ARGUMENT_PREPARE)
    val argumentWindow = functionI32(ExtensionProtocol.ARGUMENT_WINDOW)
    val argumentCommit = functionI32(ExtensionProtocol.ARGUMENT_COMMIT)
    val start = functionI32(ExtensionProtocol.START)
    val cancel = functionI32(ExtensionProtocol.CANCEL)
    val resultLength = functionI32(ExtensionProtocol.RESULT_LENGTH)
    val resultWindow = functionI32(ExtensionProtocol.RESULT_WINDOW)
    val errorLength = functionI32(ExtensionProtocol.ERROR_LENGTH)
    val errorWindow = functionI32(ExtensionProtocol.ERROR_WINDOW)

    writeExtensionArguments(memory, prepareArguments, argumentWindow, argumentCommit, arguments)

    val state = start(methodId, 0)
    if (state == ExtensionProtocol.PENDING) {
        cancel(0, 0)
        error("non-suspending extension method $methodId attempted to suspend")
    }
    return when (state) {
        ExtensionProtocol.SUCCESS ->
            readExtensionBytes(memory, resultLength, resultWindow, maxResultBytes, "result")

        ExtensionProtocol.FAILURE -> {
            val bytes = readExtensionBytes(memory, errorLength, errorWindow, maxResultBytes, "error")
            throw decodeExtensionFailure(bytes)
        }

        ExtensionProtocol.CANCELLED -> {
            val bytes = readExtensionBytes(memory, errorLength, errorWindow, maxResultBytes, "error")
            val failure = decodeExtensionFailure(bytes)
            throw CancellationException("extension call cancelled: ${failure.message}")
        }

        else -> error("invalid extension call state: $state")
    }
}

private fun writeExtensionArguments(
    memory: WasmtimeMemory,
    prepareArguments: WasmtimeI32Function,
    argumentWindow: WasmtimeI32Function,
    argumentCommit: WasmtimeI32Function,
    arguments: ByteArray,
) {
    check(prepareArguments(arguments.size, 0) == 0) { "extension rejected argument payload" }
    if (arguments.isEmpty()) return
    var offset = 0
    while (offset < arguments.size) {
        val chunk = minOf(ExtensionProtocol.BULK_WINDOW_BYTES, arguments.size - offset)
        val ptr = argumentWindow(chunk, 0)
        check(ptr >= 0) { "extension rejected argument window of $chunk bytes" }
        memory.writeFrom(ptr, arguments, offset, chunk)
        check(argumentCommit(offset, chunk) == 0) { "extension rejected argument commit at $offset ($chunk bytes)" }
        offset += chunk
    }
}

private fun readExtensionBytes(
    memory: WasmtimeMemory,
    lengthFunction: WasmtimeI32Function,
    windowFunction: WasmtimeI32Function,
    maxBytes: Int,
    label: String,
): ByteArray {
    val length = lengthFunction(0, 0)
    if (length == 0) return ByteArray(0)
    require(length in 0..maxBytes) { "invalid extension $label length: $length" }
    val output = ByteArray(length)
    var offset = 0
    while (offset < length) {
        val chunk = minOf(ExtensionProtocol.BULK_WINDOW_BYTES, length - offset)
        val ptr = windowFunction(offset, chunk)
        check(ptr >= 0) { "extension rejected $label window at $offset ($chunk bytes)" }
        memory.readInto(ptr, output, offset, chunk)
        offset += chunk
    }
    return output
}

private fun decodeExtensionFailure(bytes: ByteArray): WasmtimeExtensionException {
    if (bytes.size < 4 || bytes[0] != 'W'.code.toByte() || bytes[1] != 'E'.code.toByte() || bytes[2] != 'X'.code.toByte()) {
        return WasmtimeExtensionException("Throwable", bytes.decodeToString().ifBlank { "unknown extension error" })
    }
    var offset = 4
    fun field(): String {
        if (offset + 4 > bytes.size) return ""
        val length = (bytes[offset].toInt() and 0xff) or
            ((bytes[offset + 1].toInt() and 0xff) shl 8) or
            ((bytes[offset + 2].toInt() and 0xff) shl 16) or
            ((bytes[offset + 3].toInt() and 0xff) shl 24)
        offset += 4
        if (length < 0 || offset + length > bytes.size) return ""
        return bytes.copyOfRange(offset, offset + length).decodeToString().also { offset += length }
    }
    val type = field().ifBlank { "Throwable" }
    val message = field().ifBlank { "extension call failed" }
    val stack = field().takeIf(String::isNotBlank)
    return WasmtimeExtensionException(type, message, stack)
}

private object ExtensionProtocol {
    const val BULK_WINDOW_BYTES = 256 * 1024

    const val ARGUMENT_PREPARE = "__wasmtime_extension_argument_prepare"
    const val ARGUMENT_WINDOW = "__wasmtime_extension_argument_window"
    const val ARGUMENT_COMMIT = "__wasmtime_extension_argument_commit"
    const val START = "__wasmtime_extension_start"
    const val POLL = "__wasmtime_extension_poll"
    const val NEXT_WAKE_MILLIS = "__wasmtime_extension_next_wake_millis"
    const val CANCEL = "__wasmtime_extension_cancel"
    const val RESULT_LENGTH = "__wasmtime_extension_result_length"
    const val RESULT_WINDOW = "__wasmtime_extension_result_window"
    const val ERROR_LENGTH = "__wasmtime_extension_error_length"
    const val ERROR_WINDOW = "__wasmtime_extension_error_window"

    const val PENDING = 0
    const val SUCCESS = 1
    const val FAILURE = 2
    const val CANCELLED = 3
}
