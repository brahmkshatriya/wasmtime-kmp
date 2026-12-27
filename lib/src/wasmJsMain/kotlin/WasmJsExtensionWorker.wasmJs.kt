@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.brahmkshatriya.wasmtime

import kotlin.JsFun
import kotlin.coroutines.resumeWithException
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.Promise
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun createWasmJsExtensionWorkerTransport(
    wasm: ByteArray,
    limits: WasmtimeLimits,
    httpHandler: WasmtimeHttpHandler?,
    storage: WasmtimeStorage?,
    runtime: WasmtimeRuntime?,
    maxArgumentBytes: Int,
    maxResultBytes: Int,
): WasmtimeExtensionTransport? {
    if (!jsWorkerAvailable()) {
        return if (jsIsBrowser()) {
            object : WasmtimeExtensionTransport {
                override suspend fun invoke(methodId: Int, arguments: ByteArray): ByteArray =
                    error("Web Workers are required to execute untrusted Wasm extensions in the browser")
            }
        } else {
            null
        }
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    var activeHttpJob: Job? = null
    val session = try {
        jsCreateExtensionWorker(
            instantiateSource = WASM_JS_HOST_SOURCE,
            wasm = wasm.toJsUint8Array(),
            runtimeModules = runtime.toJsRuntimeModules(),
            storagePath = storage?.backingPath ?: "",
            guestPath = storage?.guestPath ?: "/data",
            storageReadOnly = storage?.readOnly ?: true,
            maxMemoryBytes = limits.maxMemoryBytes.toDouble(),
            maxTableElements = limits.maxTableElements.toDouble(),
            maxModuleBytes = limits.maxModuleBytes,
            maxHostCallBytes = limits.maxHostCallBytes,
            maxOutputBytes = limits.maxOutputBytes.toDouble(),
            maxWasiPollMillis = limits.maxWasiPollMillis.toDouble(),
            storageMaxBytes = storage?.maxBytes?.toDouble() ?: 0.0,
            storageMaxEntries = storage?.maxEntries ?: 0,
            storageMaxFileBytes = storage?.maxFileBytes?.toDouble() ?: 0.0,
            onClose = { scope.cancel() },
        ) { metadata, body ->
            workerHttpPromise(scope, httpHandler, limits, metadata, body) { job ->
                activeHttpJob?.cancel()
                activeHttpJob = job
                job.invokeOnCompletion {
                    if (activeHttpJob === job) activeHttpJob = null
                }
            }
        }
    } catch (failure: Throwable) {
        scope.cancel()
        throw failure
    }
    val gate = Mutex()
    return object : WasmtimeExtensionTransport {
        override val supportsPersistentResources: Boolean = true

        override suspend fun invoke(methodId: Int, arguments: ByteArray): ByteArray = gate.withLock {
            require(maxArgumentBytes == 0 || arguments.size <= maxArgumentBytes) {
                "extension argument payload is too large: ${arguments.size} > $maxArgumentBytes bytes"
            }
            val task = jsInvokeExtensionWorker(
                session = session,
                methodId = methodId,
                arguments = arguments.toJsUint8Array(),
                maxArgumentBytes = maxArgumentBytes,
                maxResultBytes = maxResultBytes,
                maxExecutionMillis = limits.maxExecutionMillis.toDouble(),
            )
            task.awaitWorkerBytes {
                activeHttpJob?.cancel()
                activeHttpJob = null
            }
        }

        override fun pauseExecutionDeadline(): AutoCloseable {
            jsPauseExtensionWorkerDeadline(session)
            var released = false
            return AutoCloseable {
                if (released) return@AutoCloseable
                released = true
                jsResumeExtensionWorkerDeadline(session)
            }
        }

        override fun close() {
            scope.cancel()
            jsCloseExtensionWorker(session)
        }
    }
}

private fun workerHttpPromise(
    scope: CoroutineScope,
    handler: WasmtimeHttpHandler?,
    limits: WasmtimeLimits,
    metadata: JsAny,
    body: JsAny,
    onJobCreated: ((Job) -> Unit)? = null,
): Promise<JsAny> = launchHttpPromise(scope, handler, limits, metadata, body, onJobCreated)

internal fun launchHttpPromise(
    scope: CoroutineScope,
    handler: WasmtimeHttpHandler?,
    limits: WasmtimeLimits,
    metadata: JsAny,
    body: JsAny,
    onJobCreated: ((Job) -> Unit)? = null,
): Promise<JsAny> = Promise { resolve, reject ->
    if (handler == null) {
        reject(jsError("HTTP capability is not available"))
        return@Promise
    }
    var settled = false
    var resultPayload: JsAny? = null
    var failure: Throwable? = null
    val job = scope.launch {
        try {
            val request = decodeHttpRequestMetadata(
                metadata.toKotlinByteArray(),
                body.toKotlinByteArray(),
            )
            val response = encodeBoundedHttpResponse(
                handler.execute(request),
                limits.maxHttpResponseBytes,
            )
            resultPayload = jsHttpResponse(
                response.metadata.toJsUint8Array(),
                response.body.toJsUint8Array(),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (throwable: Throwable) {
            failure = throwable
        }
    }
    onJobCreated?.invoke(job)
    job.invokeOnCompletion { cause ->
        if (settled) return@invokeOnCompletion
        settled = true
        val payload = resultPayload
        val error = failure ?: cause
        if (payload != null && error == null) {
            resolve(payload)
        } else {
            val message = error?.message ?: error?.toString() ?: "HTTP capability cancelled"
            reject(jsError(message))
        }
    }
}

private suspend fun JsAny.awaitWorkerBytes(
    onCancel: (() -> Unit)? = null,
): ByteArray =
    suspendCancellableCoroutine { continuation ->
        jsExtensionWorkerTaskPromise(this).then<JsAny?>(
            onFulfilled = { value ->
                if (continuation.isActive) continuation.resume(value.toKotlinByteArray()) { _, _, _ -> }
                null
            },
            onRejected = { reason ->
                if (continuation.isActive) {
                    val message = jsErrorMessage(reason)
                    when (jsErrorName(reason)) {
                        "WasmtimeExtensionCancelled" ->
                            continuation.resumeWithException(CancellationException(message))
                        "WasmtimeExtensionTimeout" ->
                            continuation.resumeWithException(WasmtimeTimeoutException(message))
                        "WasmtimeExtensionRemote" ->
                            continuation.resumeWithException(
                                WasmtimeExtensionException(
                                    remoteType = jsErrorRemoteType(reason).ifBlank { "Throwable" },
                                    message = message,
                                    guestStackTrace = jsErrorGuestStack(reason).ifBlank { null },
                                )
                            )
                        else -> continuation.resumeWithException(IllegalStateException(message))
                    }
                }
                null
            },
        ).let {}
        continuation.invokeOnCancellation {
            onCancel?.invoke()
            jsCancelExtensionWorkerTask(this)
        }
    }


@JsFun("() => typeof Worker === 'function' && typeof Blob === 'function' && typeof URL === 'function'")
private external fun jsWorkerAvailable(): Boolean

@JsFun("() => typeof window !== 'undefined' && typeof document !== 'undefined'")
private external fun jsIsBrowser(): Boolean


@JsFun(WASM_JS_EXTENSION_WORKER_SOURCE)
private external fun jsCreateExtensionWorker(
    instantiateSource: String,
    wasm: JsAny,
    runtimeModules: JsAny,
    storagePath: String,
    guestPath: String,
    storageReadOnly: Boolean,
    maxMemoryBytes: Double,
    maxTableElements: Double,
    maxModuleBytes: Int,
    maxHostCallBytes: Int,
    maxOutputBytes: Double,
    maxWasiPollMillis: Double,
    storageMaxBytes: Double,
    storageMaxEntries: Int,
    storageMaxFileBytes: Double,
    onClose: () -> Unit,
    executeHttp: (JsAny, JsAny) -> Promise<JsAny>,
): JsAny

@JsFun("(session, methodId, argumentBytes, maxArgumentBytes, maxResultBytes, maxExecutionMillis) => session.invoke(methodId, argumentBytes, maxArgumentBytes, maxResultBytes, maxExecutionMillis)")
private external fun jsInvokeExtensionWorker(
    session: JsAny,
    methodId: Int,
    arguments: JsAny,
    maxArgumentBytes: Int,
    maxResultBytes: Int,
    maxExecutionMillis: Double,
): JsAny

@JsFun("(session) => session.close()")
private external fun jsCloseExtensionWorker(session: JsAny)

@JsFun("(session) => session.pauseDeadline()")
private external fun jsPauseExtensionWorkerDeadline(session: JsAny)

@JsFun("(session) => session.resumeDeadline()")
private external fun jsResumeExtensionWorkerDeadline(session: JsAny)

@JsFun("(task) => task.promise")
private external fun jsExtensionWorkerTaskPromise(task: JsAny): Promise<JsAny>

@JsFun("(task) => task.cancel()")
private external fun jsCancelExtensionWorkerTask(task: JsAny)
