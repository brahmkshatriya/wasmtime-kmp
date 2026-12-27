@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.brahmkshatriya.wasmtime

import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny

internal actual fun createPlatformWasmtimeModule(
    wasm: ByteArray,
): PlatformWasmtimeModule {
    validateWasmJsModuleSandbox(wasm)
    return WasmJsWasmtimeModule(jsCompileModule(wasm.toJsUint8Array()))
}

internal actual fun createPlatformWasmtimeInstance(
    wasm: ByteArray,
    limits: WasmtimeLimits,
    httpHandler: WasmtimeHttpHandler?,
    storage: WasmtimeStorage?,
    runtime: WasmtimeRuntime?,
    imports: WasmtimeImports,
): PlatformWasmtimeInstance {
    validateWasmJsModuleSandbox(wasm, limits)
    return WasmJsWasmtimeModule(jsCompileModule(wasm.toJsUint8Array()))
        .instantiate(limits, httpHandler, storage, runtime, imports)
}

private const val MAX_WASM_JS_MEMORIES = 1
private const val MAX_WASM_JS_TABLES = 4
private const val WASM_PAGE_BYTES = 65_536L

private class WasmU32(val value: Int, val nextOffset: Int)

private fun validateWasmJsModuleSandbox(wasm: ByteArray, limits: WasmtimeLimits? = null) {
    if (wasm.size < 8 || wasm[0] != 0.toByte() || wasm[1] != 0x61.toByte() ||
        wasm[2] != 0x73.toByte() || wasm[3] != 0x6d.toByte()
    ) {
        return
    }
    var offset = 8
    while (offset < wasm.size) {
        val sectionId = wasm[offset++].toInt() and 0xff
        val sectionSize = readWasmU32(wasm, offset) ?: return
        val payloadStart = sectionSize.nextOffset
        val payloadEnd = payloadStart + sectionSize.value
        if (payloadEnd < payloadStart || payloadEnd > wasm.size) return
        when (sectionId) {
            4 -> validateWasmTableSection(wasm, payloadStart)
            5 -> validateWasmMemorySection(wasm, payloadStart, payloadEnd, limits)
        }
        offset = payloadEnd
    }
}

private fun validateWasmTableSection(wasm: ByteArray, start: Int) {
    val count = readWasmU32(wasm, start)?.value ?: return
    if (count > MAX_WASM_JS_TABLES) {
        throw IllegalStateException("Wasm module exceeds maximum table count ($count > $MAX_WASM_JS_TABLES)")
    }
}

private fun validateWasmMemorySection(wasm: ByteArray, start: Int, end: Int, limits: WasmtimeLimits?) {
    val count = readWasmU32(wasm, start) ?: return
    if (count.value > MAX_WASM_JS_MEMORIES) {
        throw IllegalStateException("multi-memory WebAssembly modules are not permitted")
    }
    val maxPages = limits?.maxMemoryBytes?.takeIf { it > 0L }?.let { it / WASM_PAGE_BYTES }
    var cursor = count.nextOffset
    for (index in 0 until count.value) {
        if (cursor >= end) return
        val flags = readWasmU32(wasm, cursor) ?: return
        if ((flags.value and 1.inv()) != 0) {
            throw IllegalStateException("unsupported WebAssembly memory flags: ${flags.value}")
        }
        val minimum = readWasmU32(wasm, flags.nextOffset) ?: return
        if (maxPages != null && minimum.value.toLong() > maxPages) {
            throw IllegalStateException("Wasm memory minimum (${minimum.value} pages) exceeds configured limit")
        }
        cursor = if ((flags.value and 1) != 0) {
            readWasmU32(wasm, minimum.nextOffset)?.nextOffset ?: return
        } else {
            minimum.nextOffset
        }
    }
}

private fun readWasmU32(bytes: ByteArray, start: Int): WasmU32? {
    var result = 0
    var shift = 0
    var offset = start
    while (offset < bytes.size && shift < 35) {
        val byte = bytes[offset++].toInt() and 0xff
        result = result or ((byte and 0x7f) shl shift)
        if ((byte and 0x80) == 0) return WasmU32(result, offset)
        shift += 7
    }
    return null
}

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
