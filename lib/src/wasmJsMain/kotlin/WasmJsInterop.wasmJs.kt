@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.brahmkshatriya.wasmtime

import kotlin.JsFun
import kotlin.coroutines.resumeWithException
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.Promise
import kotlinx.coroutines.suspendCancellableCoroutine

internal fun ByteArray.toJsUint8Array(): JsAny {
    val array = jsNewUint8Array(size)
    for (index in indices) {
        jsSetUint8(array, index, this[index].toInt() and 0xff)
    }
    return array
}

internal fun JsAny.toKotlinByteArray(): ByteArray {
    val size = jsArrayLength(this)
    return ByteArray(size) { index -> jsGetUint8(this, index).toByte() }
}

internal suspend fun Promise<JsAny>.awaitInt(
    onCancel: (() -> Unit)? = null,
): Int =
    suspendCancellableCoroutine { continuation ->
        then<JsAny?>(
            onFulfilled = { value ->
                if (continuation.isActive) {
                    continuation.resume(jsToInt(value)) { _, _, _ -> }
                }
                null
            },
            onRejected = { reason ->
                if (continuation.isActive) {
                    continuation.resumeWithException(
                        IllegalStateException(jsErrorMessage(reason))
                    )
                }
                null
            },
        ).let {}
        if (onCancel != null) {
            continuation.invokeOnCancellation { onCancel() }
        }
    }

@JsFun("(size) => new Uint8Array(size)")
private external fun jsNewUint8Array(size: Int): JsAny

@JsFun("(array, index, value) => { array[index] = value & 255; }")
private external fun jsSetUint8(array: JsAny, index: Int, value: Int)

@JsFun("(array) => array.length")
private external fun jsArrayLength(array: JsAny): Int

@JsFun("(array, index) => array[index]")
private external fun jsGetUint8(array: JsAny, index: Int): Int

@JsFun("(bytes) => new WebAssembly.Module(bytes)")
internal external fun jsCompileModule(bytes: JsAny): JsAny


@JsFun(WASM_JS_HOST_SOURCE)
internal external fun jsInstantiateModule(
    module: JsAny,
    runtimeModules: JsAny,
    customImports: JsAny,
    storagePath: String,
    guestPath: String,
    storageReadOnly: Boolean,
    maxHostCallBytes: Int,
    maxOutputBytes: Double,
    maxWasiPollMillis: Double,
    storageMaxBytes: Double,
    storageMaxEntries: Int,
    storageMaxFileBytes: Double,
    invokeHost: (Int, String) -> String,
    executeHttp: (JsAny, JsAny) -> Promise<JsAny>,
): JsAny

@JsFun("""(runtime, name) => {
    const direct = runtime.instance.exports[name];
    if (typeof direct === 'function') return direct;
    if (name.startsWith('__wasmtime_extension_') && Array.isArray(runtime.linkedInstances)) {
        for (let i = runtime.linkedInstances.length - 1; i >= 0; i--) {
            const candidate = runtime.linkedInstances[i].exports[name];
            if (typeof candidate === 'function') return candidate;
        }
    }
    return null;
}""")
internal external fun jsGetExportedFunction(runtime: JsAny, name: String): JsAny?

@JsFun("(fn, first, second) => fn(first, second) | 0")
internal external fun jsCallI32(fn: JsAny, first: Int, second: Int): Int


@JsFun("""(fn, parameterKinds, resultKinds, encodedArguments) => {
    const parseKinds = (csv) => csv.length === 0 ? [] : csv.split(',').map(Number);
    const params = parseKinds(parameterKinds);
    const results = parseKinds(resultKinds);
    const tokens = params.length === 0 ? [] : encodedArguments.split(',');
    if (tokens.length !== params.length) throw new Error('Wasm argument count mismatch');

    const buffer = new ArrayBuffer(8);
    const view = new DataView(buffer);
    const fromBits = (kind, encoded) => {
        const bits = BigInt('0x' + (encoded.length === 0 ? '0' : encoded));
        switch (kind) {
            case 0: return Number(BigInt.asIntN(32, bits));
            case 1: return BigInt.asIntN(64, bits);
            case 2:
                view.setUint32(0, Number(BigInt.asUintN(32, bits)), true);
                return view.getFloat32(0, true);
            case 3:
                view.setBigUint64(0, BigInt.asUintN(64, bits), true);
                return view.getFloat64(0, true);
            default: throw new Error('unsupported Wasm scalar type');
        }
    };
    const toBits = (kind, value) => {
        switch (kind) {
            case 0: return BigInt.asUintN(32, BigInt(value | 0)).toString(16);
            case 1: return BigInt.asUintN(64, value).toString(16);
            case 2:
                view.setFloat32(0, value, true);
                return view.getUint32(0, true).toString(16);
            case 3:
                view.setFloat64(0, value, true);
                return view.getBigUint64(0, true).toString(16);
            default: throw new Error('unsupported Wasm scalar type');
        }
    };

    const args = params.map((kind, index) => fromBits(kind, tokens[index]));
    const raw = fn(...args);
    const values = results.length === 0 ? [] : (results.length === 1 ? [raw] : raw);
    if (values.length !== results.length) throw new Error('Wasm result count mismatch');
    return values.map((value, index) => toBits(results[index], value)).join(',');
}""")
internal external fun jsCallGeneric(
    fn: JsAny,
    parameterKinds: String,
    resultKinds: String,
    encodedArguments: String,
): String

@JsFun("""(runtime, name) => {
    const memory = runtime.instance.exports[name] || (name === 'memory' ? runtime.memory : null);
    if (!(memory instanceof WebAssembly.Memory)) throw new Error('memory export not found: ' + name);
    return memory.buffer.byteLength;
}""")
internal external fun jsExportMemorySize(runtime: JsAny, name: String): Int

@JsFun("""(runtime, name, offset, length) => {
    const memory = runtime.instance.exports[name] || (name === 'memory' ? runtime.memory : null);
    if (!(memory instanceof WebAssembly.Memory)) throw new Error('memory export not found: ' + name);
    if (offset < 0 || length < 0 || offset + length > memory.buffer.byteLength) {
        throw new Error('memory range is out of bounds');
    }
    return new Uint8Array(memory.buffer, offset, length).slice();
}""")
internal external fun jsExportMemoryRead(
    runtime: JsAny,
    name: String,
    offset: Int,
    length: Int,
): JsAny

@JsFun("""(runtime, name, offset, bytes) => {
    const memory = runtime.instance.exports[name] || (name === 'memory' ? runtime.memory : null);
    if (!(memory instanceof WebAssembly.Memory)) throw new Error('memory export not found: ' + name);
    if (offset < 0 || offset + bytes.length > memory.buffer.byteLength) {
        throw new Error('memory range is out of bounds');
    }
    new Uint8Array(memory.buffer, offset, bytes.length).set(bytes);
}""")
internal external fun jsExportMemoryWrite(
    runtime: JsAny,
    name: String,
    offset: Int,
    bytes: JsAny,
)

@JsFun("""(fn, first, second) => {
    try {
        if (typeof WebAssembly.promising === 'function') {
            return WebAssembly.promising(fn)(first, second);
        }
        return Promise.resolve(fn(first, second));
    } catch (error) {
        return Promise.reject(error);
    }
}""")
internal external fun jsCallI32Async(fn: JsAny, first: Int, second: Int): Promise<JsAny>



@JsFun("(error) => error && error.name ? String(error.name) : ''")
internal external fun jsErrorName(error: JsAny): String

@JsFun("(value) => value | 0")
internal external fun jsToInt(value: JsAny): Int

@JsFun("(metadata, body) => ({ metadata, body })")
internal external fun jsHttpResponse(metadata: JsAny, body: JsAny): JsAny

@JsFun("(message) => new Error(message)")
internal external fun jsError(message: String): JsAny

@JsFun("(error) => error && error.message ? String(error.message) : String(error)")
internal external fun jsErrorMessage(error: JsAny): String

@JsFun("(error) => error && error.remoteType ? String(error.remoteType) : ''")
internal external fun jsErrorRemoteType(error: JsAny): String

@JsFun("(error) => error && error.guestStack ? String(error.guestStack) : ''")
internal external fun jsErrorGuestStack(error: JsAny): String

@JsFun("(runtime) => runtime.memory.buffer.byteLength")
internal external fun jsMemorySize(runtime: JsAny): Int


@JsFun("() => []")
internal external fun jsNewArray(): JsAny

@JsFun("(array, name, bytes) => { array.push({ name, bytes }); }")
internal external fun jsPushRuntimeModule(array: JsAny, name: String, bytes: JsAny)


@JsFun("(array, module, name, params, results, index) => { array.push({ module, name, params, results, index }); }")
internal external fun jsPushHostImport(
    array: JsAny,
    module: String,
    name: String,
    params: String,
    results: String,
    index: Int,
)
