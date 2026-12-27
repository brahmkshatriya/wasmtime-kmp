package dev.brahmkshatriya.wasmtime.worker

import dev.brahmkshatriya.wasmtime.WasmtimeExtensionException
import dev.brahmkshatriya.wasmtime.WasmtimeExtensionTransport
import dev.brahmkshatriya.wasmtime.WasmtimeHostServices
import dev.brahmkshatriya.wasmtime.WasmtimeHttpHandler
import dev.brahmkshatriya.wasmtime.WasmtimeHttpResponse
import dev.brahmkshatriya.wasmtime.WasmtimeLimits
import dev.brahmkshatriya.wasmtime.WasmtimeLoadedExtension
import dev.brahmkshatriya.wasmtime.WasmtimeRuntime
import dev.brahmkshatriya.wasmtime.WasmtimeRuntimeModule
import dev.brahmkshatriya.wasmtime.WasmtimeTimeoutException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

private class RawTestProxy(
    val transport: WasmtimeExtensionTransport,
)

class WasmtimeProcessWorkerTest {
    @Test
    fun standaloneWorkerHandlesEchoHttpAndStructuredErrors() = runBlocking {
        val seenUrls = mutableListOf<String>()
        val pool = WasmtimeProcessWorkerPool(
            WasmtimeWorkerConfig(
                processNamePrefix = "test-ext-",
                useZygote = false,
                fallbackInProcess = false,
            ),
        )
        assertTrue(pool.isProcessIsolationSupported)
        try {
            val loaded = pool.loadExtension(
                wasm = buildExtensionProtocolWasm(useHelperImport = false),
                extensionId = "demo.standalone",
                extensionName = "Standalone Demo",
                services = WasmtimeHostServices(
                    http = WasmtimeHttpHandler { request ->
                        seenUrls += "${request.method} ${request.url}"
                        WasmtimeHttpResponse(
                            statusCode = 200,
                            body = "pong-from-host".encodeToByteArray(),
                        )
                    },
                ),
                limits = WasmtimeLimits(maxExecutionMillis = 10_000L, fuel = 0L),
                proxyFactory = ::RawTestProxy,
            )
            try {
                // Method 1: echo arguments across IPC
                val payload = "hello isolated worker".encodeToByteArray()
                val echoed = loaded.api.transport.invoke(methodId = 1, arguments = payload)
                assertContentEquals(payload, echoed)

                // Method 2: guest HTTP call routed back through host WasmtimeHostServices
                val httpResult = loaded.api.transport.invoke(methodId = 2)
                assertEquals("pong-from-host", httpResult.decodeToString())
                assertEquals(listOf("GET https://worker.test/ping"), seenUrls)

                // Method 3: structured WEX guest exception propagated across IPC
                val err = assertFailsWith<WasmtimeExtensionException> {
                    loaded.api.transport.invoke(methodId = 3)
                }
                assertEquals("TestGuestError", err.remoteType)
                assertEquals("boom from worker", err.message)
            } finally {
                loaded.shutdown()
            }
        } finally {
            pool.close()
        }
    }

    @Test
    fun runtimeWithZygoteSpawnsMultipleIsolatedWorkers() = runBlocking {
        val helperRuntime = WasmtimeRuntime(
            modules = listOf(
                WasmtimeRuntimeModule(
                    name = "helper",
                    wasm = buildHelperRuntimeWasm(),
                ),
            ),
        )
        val extWasm = buildExtensionProtocolWasm(useHelperImport = true, includeHttpImports = false)
        val pool = WasmtimeProcessWorkerPool(
            WasmtimeWorkerConfig(
                processNamePrefix = "zyg-",
                zygoteProcessName = "zyg-master",
                useZygote = true,
                fallbackInProcess = false,
            ),
        )
        try {
            val first = pool.loadExtension(
                wasm = extWasm,
                extensionId = "demo.one",
                extensionName = "First",
                runtime = helperRuntime,
                limits = WasmtimeLimits(maxExecutionMillis = 10_000L, fuel = 0L),
                proxyFactory = ::RawTestProxy,
            )
            val second = pool.loadExtension(
                wasm = extWasm,
                extensionId = "demo.two",
                extensionName = "Second",
                runtime = helperRuntime,
                limits = WasmtimeLimits(maxExecutionMillis = 10_000L, fuel = 0L),
                proxyFactory = ::RawTestProxy,
            )
            try {
                // Method 1 with helper import doubles the first byte (21 -> 42, 15 -> 30).
                val r1 = first.api.transport.invoke(methodId = 1, arguments = byteArrayOf(21, 9))
                val r2 = second.api.transport.invoke(methodId = 1, arguments = byteArrayOf(15, 7))
                assertContentEquals(byteArrayOf(42, 9), r1)
                assertContentEquals(byteArrayOf(30, 7), r2)
            } finally {
                first.shutdown()
                second.shutdown()
            }
        } finally {
            pool.close()
        }
    }

    @Test
    fun executionDeadlinePauseWorksAcrossWorkerIpc() = runBlocking {
        val pool = WasmtimeProcessWorkerPool(
            WasmtimeWorkerConfig(useZygote = false, fallbackInProcess = false),
        )
        var loadedRef: WasmtimeLoadedExtension<RawTestProxy>? = null
        var shouldPause = true
        val http = WasmtimeHttpHandler {
            delayWithOptionalPause(
                pause = shouldPause,
                pauseAction = { loadedRef?.pauseExecutionDeadline() },
            )
            WasmtimeHttpResponse(statusCode = 200, body = "ok".encodeToByteArray())
        }
        try {
            val loaded = pool.loadExtension(
                wasm = buildExtensionProtocolWasm(useHelperImport = false),
                extensionId = "demo.deadline",
                extensionName = "Deadline",
                services = WasmtimeHostServices(http = http),
                limits = WasmtimeLimits(maxExecutionMillis = 200L, fuel = 0L),
                proxyFactory = ::RawTestProxy,
            )
            loadedRef = loaded
            try {
                // With pauseExecutionDeadline(), a 450ms host wait succeeds despite a 200ms deadline.
                val ok = loaded.api.transport.invoke(methodId = 2)
                assertEquals("ok", ok.decodeToString())

                // Without pausing, a 450ms wait exceeds the 200ms deadline.
                shouldPause = false
                val failure = assertFailsWith<Throwable> {
                    loaded.api.transport.invoke(methodId = 2)
                }
                assertDeadlineFailure(failure)
            } finally {
                loaded.shutdown()
            }
        } finally {
            pool.close()
        }
    }

    private suspend fun delayWithOptionalPause(
        pause: Boolean,
        pauseAction: () -> AutoCloseable?,
    ) {
        if (!pause) {
            delay(450.milliseconds)
            return
        }
        val handle = pauseAction()
        try {
            delay(450.milliseconds)
        } finally {
            handle?.close()
        }
    }

    private fun assertDeadlineFailure(failure: Throwable) {
        assertTrue(
            failure is WasmtimeTimeoutException ||
                failure.message?.contains("deadline", ignoreCase = true) == true ||
                failure.message?.contains("timed out", ignoreCase = true) == true,
            "Expected timeout/deadline error, got: $failure",
        )
    }
}

/* ---------- Minimal hand-assembled Wasm builders for worker integration tests ---------- */

private fun uleb(value: Int): ByteArray {
    val out = mutableListOf<Byte>()
    var cur = value
    do {
        var b = cur and 0x7f
        cur = cur ushr 7
        if (cur != 0) b = b or 0x80
        out += b.toByte()
    } while (cur != 0)
    return out.toByteArray()
}

private fun sleb(value: Int): ByteArray {
    val out = mutableListOf<Byte>()
    var cur = value
    while (true) {
        val b = cur and 0x7f
        val next = cur shr 7
        val signBit = (b and 0x40) != 0
        val done = (next == 0 && !signBit) || (next == -1 && signBit)
        out += (if (done) b else b or 0x80).toByte()
        cur = next
        if (done) return out.toByteArray()
    }
}

private fun concat(vararg parts: ByteArray): ByteArray {
    val total = parts.sumOf { it.size }
    val out = ByteArray(total)
    var off = 0
    for (p in parts) {
        p.copyInto(out, off)
        off += p.size
    }
    return out
}

private fun vec(items: List<ByteArray>): ByteArray = concat(uleb(items.size), *items.toTypedArray())
private fun wasmName(text: String): ByteArray = text.encodeToByteArray().let { concat(uleb(it.size), it) }
private fun section(id: Int, payload: ByteArray): ByteArray = concat(byteArrayOf(id.toByte()), uleb(payload.size), payload)
private fun funcType(params: Int): ByteArray = concat(byteArrayOf(0x60), vec(List(params) { byteArrayOf(0x7f) }), vec(listOf(byteArrayOf(0x7f))))
private fun importFunc(mod: String, field: String, typeIdx: Int): ByteArray = concat(wasmName(mod), wasmName(field), byteArrayOf(0x00), uleb(typeIdx))
private fun exportItem(field: String, kind: Int, idx: Int): ByteArray = concat(wasmName(field), byteArrayOf(kind.toByte()), uleb(idx))
private fun i32Const(v: Int): ByteArray = concat(byteArrayOf(0x41), sleb(v))
private fun body(vararg instructions: ByteArray): ByteArray = concat(*instructions, byteArrayOf(0x0b)).let { concat(uleb(it.size), it) }
private fun mutI32Global(initial: Int): ByteArray = concat(byteArrayOf(0x7f, 0x01), i32Const(initial), byteArrayOf(0x0b))

/** Helper open-world runtime module exporting `double_byte(x: i32) -> i32`. */
private fun buildHelperRuntimeWasm(): ByteArray {
    val typeSec = section(1, vec(listOf(funcType(1))))
    val funcSec = section(3, vec(listOf(uleb(0))))
    val exportSec = section(7, vec(listOf(exportItem("double_byte", 0, 0))))
    val code = body(
        byteArrayOf(0x00), // 0 locals
        byteArrayOf(0x20, 0x00), // local.get 0
        byteArrayOf(0x20, 0x00), // local.get 0
        byteArrayOf(0x6a), // i32.add
    )
    val codeSec = section(10, vec(listOf(code)))
    return concat(byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00), typeSec, funcSec, exportSec, codeSec)
}

private fun buildWexErrorBytes(remoteType: String, message: String): ByteArray {
    val t = remoteType.encodeToByteArray()
    val m = message.encodeToByteArray()
    fun u32le(v: Int) = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 24) and 0xFF).toByte(),
    )
    return concat(
        byteArrayOf('W'.code.toByte(), 'E'.code.toByte(), 'X'.code.toByte(), 1),
        u32le(t.size),
        t,
        u32le(m.size),
        m,
        u32le(0),
    )
}

/**
 * Minimal Wasm module implementing all 11 `__wasmtime_extension_*` protocol exports:
 * - Method 1: echo argument bytes (if [useHelperImport], doubles byte 0 via `helper::double_byte`)
 * - Method 2: executes `GET https://worker.test/ping` via `ktor_wasi` and returns the response body
 * - Method 3: fails with structured WEX error (`TestGuestError`: `"boom from worker"`)
 * - onLoad / onUnload / unknown: returns empty success
 */
private fun buildExtensionProtocolWasm(
    useHelperImport: Boolean,
    includeHttpImports: Boolean = true,
): ByteArray {
    val httpMeta = "GET\u0000https://worker.test/ping\u0000".encodeToByteArray()
    val wexErr = buildWexErrorBytes("TestGuestError", "boom from worker")

    // Types: 0=(i32,i32)->i32, 1=(i32,i32,i32)->i32, 2=(i32)->i32
    val typeSec = section(1, vec(listOf(funcType(2), funcType(3), funcType(1))))

    val imports = buildList {
        if (includeHttpImports) {
            add(importFunc("ktor_wasi", "request_create", 0))
            add(importFunc("ktor_wasi", "request_metadata_copy", 1))
            add(importFunc("ktor_wasi", "request_execute", 2))
            add(importFunc("ktor_wasi", "response_body_length", 2))
            add(importFunc("ktor_wasi", "response_body_copy", 1))
            add(importFunc("ktor_wasi", "request_close", 2))
        }
        if (useHelperImport) add(importFunc("helper", "double_byte", 2))
    }
    val importSec = section(2, vec(imports))
    val helperFuncIdx = if (includeHttpImports) 6 else 0
    val baseIdx = imports.size

    // 11 defined functions, all type 0: (i32, i32) -> i32
    val funcSec = section(3, vec(List(11) { uleb(0) }))
    val memSec = section(5, vec(listOf(byteArrayOf(0x00, 0x01))))

    // Globals: 0=arg_len, 1=res_ptr, 2=res_len, 3=err_ptr, 4=err_len
    val globalSec = section(6, vec(List(5) { mutI32Global(0) }))

    val exportNames = listOf(
        "__wasmtime_extension_argument_prepare",
        "__wasmtime_extension_argument_window",
        "__wasmtime_extension_argument_commit",
        "__wasmtime_extension_start",
        "__wasmtime_extension_poll",
        "__wasmtime_extension_next_wake_millis",
        "__wasmtime_extension_cancel",
        "__wasmtime_extension_result_length",
        "__wasmtime_extension_result_window",
        "__wasmtime_extension_error_length",
        "__wasmtime_extension_error_window",
    )
    val exports = listOf(exportItem("memory", 2, 0)) + exportNames.mapIndexed { i, n ->
        exportItem(n, 0, baseIdx + i)
    }
    val exportSec = section(7, vec(exports))

    val fnArgPrepare = body(byteArrayOf(0x00, 0x20, 0x00, 0x24, 0x00), i32Const(0))
    val fnArgWindow = body(byteArrayOf(0x00), i32Const(1024))
    val fnArgCommit = body(byteArrayOf(0x00), i32Const(0))

    val helperTransform = if (useHelperImport) {
        // if (global.get 0 > 0) memory[1024] = helper::double_byte(memory[1024])
        concat(
            byteArrayOf(0x23, 0x00), i32Const(0), byteArrayOf(0x4a), // global 0 > 0
            byteArrayOf(0x04, 0x40), // if void
            i32Const(1024),
            i32Const(1024), byteArrayOf(0x2d, 0x00, 0x00), // i32.load8_u
            byteArrayOf(0x10), uleb(helperFuncIdx), // call helper::double_byte
            byteArrayOf(0x3a, 0x00, 0x00), // i32.store8
            byteArrayOf(0x0b), // end if
        )
    } else {
        ByteArray(0)
    }

    val httpMethodBranch = if (includeHttpImports) {
        concat(
            byteArrayOf(0x20, 0x00), i32Const(2), byteArrayOf(0x46),
            byteArrayOf(0x04, 0x40),
            i32Const(httpMeta.size), i32Const(0), byteArrayOf(0x10, 0x00, 0x21, 0x02),
            byteArrayOf(0x20, 0x02), i32Const(0), i32Const(httpMeta.size), byteArrayOf(0x10, 0x01, 0x1a),
            byteArrayOf(0x20, 0x02, 0x10, 0x02, 0x1a),
            byteArrayOf(0x20, 0x02, 0x10, 0x03, 0x21, 0x03),
            byteArrayOf(0x20, 0x02), i32Const(2048), byteArrayOf(0x20, 0x03, 0x10, 0x04, 0x1a),
            byteArrayOf(0x20, 0x02, 0x10, 0x05, 0x1a),
            i32Const(2048), byteArrayOf(0x24, 0x01),
            byteArrayOf(0x20, 0x03, 0x24, 0x02),
            i32Const(1), byteArrayOf(0x0f),
            byteArrayOf(0x0b),
        )
    } else {
        ByteArray(0)
    }

    // fnStart(methodId: local 0, unused: local 1), locals: local 2 = handle, local 3 = body_len
    val fnStart = body(
        byteArrayOf(0x01, 0x02, 0x7f), // 2 i32 locals
        // if (methodId == 1): echo buffer at 1024
        byteArrayOf(0x20, 0x00), i32Const(1), byteArrayOf(0x46),
        byteArrayOf(0x04, 0x40),
        helperTransform,
        i32Const(1024), byteArrayOf(0x24, 0x01), // res_ptr = 1024
        byteArrayOf(0x23, 0x00, 0x24, 0x02), // res_len = arg_len
        i32Const(1), byteArrayOf(0x0f), // return SUCCESS
        byteArrayOf(0x0b),
        httpMethodBranch,
        // if (methodId == 3): return WEX error at offset 512
        byteArrayOf(0x20, 0x00), i32Const(3), byteArrayOf(0x46),
        byteArrayOf(0x04, 0x40),
        i32Const(512), byteArrayOf(0x24, 0x03), // err_ptr = 512
        i32Const(wexErr.size), byteArrayOf(0x24, 0x04), // err_len = wexErr.size
        i32Const(2), byteArrayOf(0x0f), // return FAILURE
        byteArrayOf(0x0b),
        // default (onLoad / onUnload): empty SUCCESS
        i32Const(0), byteArrayOf(0x24, 0x02),
        i32Const(1),
    )

    val fnPoll = body(byteArrayOf(0x00), i32Const(1))
    val fnNextWake = body(byteArrayOf(0x00), i32Const(1))
    val fnCancel = body(byteArrayOf(0x00), i32Const(0))
    val fnResLen = body(byteArrayOf(0x00, 0x23, 0x02))
    val fnResWin = body(byteArrayOf(0x00, 0x23, 0x01, 0x20, 0x00, 0x6a))
    val fnErrLen = body(byteArrayOf(0x00, 0x23, 0x04))
    val fnErrWin = body(byteArrayOf(0x00, 0x23, 0x03, 0x20, 0x00, 0x6a))

    val codeSec = section(
        10,
        vec(
            listOf(
                fnArgPrepare, fnArgWindow, fnArgCommit, fnStart, fnPoll, fnNextWake,
                fnCancel, fnResLen, fnResWin, fnErrLen, fnErrWin,
            ),
        ),
    )
    val dataSec = section(
        11,
        vec(
            listOf(
                concat(byteArrayOf(0x00), i32Const(0), byteArrayOf(0x0b), uleb(httpMeta.size), httpMeta),
                concat(byteArrayOf(0x00), i32Const(512), byteArrayOf(0x0b), uleb(wexErr.size), wexErr),
            ),
        ),
    )
    return concat(
        byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00),
        typeSec, importSec, funcSec, memSec, globalSec, exportSec, codeSec, dataSec,
    )
}
