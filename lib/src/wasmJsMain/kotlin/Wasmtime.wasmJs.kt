@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.brahmkshatriya.wasmtime

import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny

internal actual fun createPlatformWasmtimeModule(
    wasm: ByteArray,
): PlatformWasmtimeModule = WasmJsWasmtimeModule(jsCompileModule(wasm.toJsUint8Array()))

internal actual fun createPlatformWasmtimeInstance(
    wasm: ByteArray,
    limits: WasmtimeLimits,
    httpHandler: WasmtimeHttpHandler?,
    storage: WasmtimeStorage?,
    runtime: WasmtimeRuntime?,
    imports: WasmtimeImports,
): PlatformWasmtimeInstance = WasmJsWasmtimeModule(jsCompileModule(wasm.toJsUint8Array()))
    .instantiate(limits, httpHandler, storage, runtime, imports)

internal actual fun createPlatformWasmtimeExtensionTransport(
    wasm: ByteArray,
    limits: WasmtimeLimits,
    httpHandler: WasmtimeHttpHandler?,
    storage: WasmtimeStorage?,
    runtime: WasmtimeRuntime?,
    maxArgumentBytes: Int,
    maxResultBytes: Int,
): WasmtimeExtensionTransport? = createWasmJsExtensionWorkerTransport(
    wasm = wasm,
    limits = limits,
    httpHandler = httpHandler,
    storage = storage,
    runtime = runtime,
    maxArgumentBytes = maxArgumentBytes,
    maxResultBytes = maxResultBytes,
)

internal fun WasmtimeImports.toJsHostImports(): JsAny =
    jsNewArray().also { array ->
        functions.forEachIndexed { index, function ->
            jsPushHostImport(
                array = array,
                module = function.module,
                name = function.name,
                params = function.type.parameters.toKindString(),
                results = function.type.results.toKindString(),
                index = index,
            )
        }
    }

internal fun WasmtimeRuntime?.toJsRuntimeModules(): JsAny {
    val array = jsNewArray()
    this?.modules?.forEach { module ->
        jsPushRuntimeModule(array, module.name, module.wasm.toJsUint8Array())
    }
    return array
}
