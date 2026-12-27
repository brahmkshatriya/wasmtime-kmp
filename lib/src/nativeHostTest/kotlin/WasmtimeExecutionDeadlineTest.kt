package dev.brahmkshatriya.wasmtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class WasmtimeExecutionDeadlineTest {
    @Test
    fun pauseableDeadlineExpiresWhenUnpaused() = runBlocking {
        val deadline = PauseableExecutionDeadline()
        assertFailsWith<WasmtimeTimeoutException> {
            deadline.withDeadline(80.milliseconds) {
                delay(400.milliseconds)
            }
        }
        Unit
    }

    @Test
    fun pauseableDeadlineExtendsBudgetWhilePaused() = runBlocking {
        val transitions = mutableListOf<Boolean>()
        val deadline = PauseableExecutionDeadline { paused -> transitions += paused }
        val result = deadline.withDeadline(120.milliseconds) {
            delay(30.milliseconds)
            deadline.pause().use {
                delay(260.milliseconds)
            }
            delay(20.milliseconds)
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(listOf(true, false), transitions)
    }

    @Test
    fun nestedPausesStayPausedUntilLastHandleClosesAndCloseIsIdempotent() = runBlocking {
        val transitions = mutableListOf<Boolean>()
        val deadline = PauseableExecutionDeadline { paused -> transitions += paused }
        val result = deadline.withDeadline(100.milliseconds) {
            val first = deadline.pause()
            val second = deadline.pause()
            delay(130.milliseconds)
            first.close()
            first.close() // Idempotent close must not prematurely resume.
            delay(130.milliseconds)
            second.close()
            second.close()
            "done"
        }
        assertEquals("done", result)
        assertEquals(listOf(true, false), transitions)
    }

    @Test
    fun callerCancellationPropagatesAsCancellationNotTimeout() = runBlocking {
        val deadline = PauseableExecutionDeadline()
        val entered = CompletableDeferred<Unit>()
        val job = async {
            deadline.withDeadline(500.milliseconds) {
                deadline.pause().use {
                    entered.complete(Unit)
                    delay(5_000.milliseconds)
                }
            }
        }
        entered.await()
        job.cancel()
        assertFailsWith<CancellationException> {
            job.await()
        }
        Unit
    }

    @Test
    fun nativeAsyncCallSurvivesLongerPausedHostCallbackAndContinuesExecutingWasm() = runBlocking {
        lateinit var instance: WasmtimeInstance
        val wasm = buildHttpLoopWasm()
        instance = Wasmtime.load(
            wasm = wasm,
            limits = WasmtimeLimits(
                fuel = 0L,
                maxExecutionMillis = 120L,
            ),
            httpHandler = WasmtimeHttpHandler {
                instance.setExecutionDeadlinePaused(true)
                try {
                    delay(320.milliseconds)
                } finally {
                    instance.setExecutionDeadlinePaused(false)
                }
                WasmtimeHttpResponse(statusCode = 200)
            },
        )
        try {
            // Post-HTTP loop iterations ensure Wasmtime checks epoch backedges after resuming.
            val result = instance.callI32Async("run", 10_000, 7)
            assertEquals(10_007, result)
        } finally {
            instance.close()
        }
    }

    @Test
    fun nativeAsyncCallStillTimesOutWhenHostCallbackIsNotPaused() = runBlocking {
        val wasm = buildHttpLoopWasm()
        val instance = Wasmtime.load(
            wasm = wasm,
            limits = WasmtimeLimits(
                fuel = 0L,
                maxExecutionMillis = 100L,
            ),
            httpHandler = WasmtimeHttpHandler {
                delay(320.milliseconds)
                WasmtimeHttpResponse(statusCode = 200)
            },
        )
        try {
            val error = assertFailsWith<IllegalStateException> {
                instance.callI32Async("run", 10, 0)
            }
            assertTrue(
                error.message?.contains("deadline", ignoreCase = true) == true,
                "Expected deadline error, got: ${error.message}",
            )
        } finally {
            instance.close()
        }
    }
}

/**
 * Minimal Wasm module exporting `memory` and `run(loopCount: i32, offset: i32) -> i32`:
 * performs one async `ktor_wasi::request_execute`, closes the request, then loops `loopCount`
 * times (exercising Wasmtime epoch backedge checks after resume) and returns `loopCount + offset`.
 */
private fun buildHttpLoopWasm(): ByteArray {
    val metadata = "GET\u0000https://example.invalid\u0000".encodeToByteArray()

    fun uleb(value: Int): ByteArray {
        val out = mutableListOf<Byte>()
        var current = value
        do {
            var b = current and 0x7f
            current = current ushr 7
            if (current != 0) b = b or 0x80
            out += b.toByte()
        } while (current != 0)
        return out.toByteArray()
    }

    fun sleb(value: Int): ByteArray {
        val out = mutableListOf<Byte>()
        var current = value
        while (true) {
            val b = current and 0x7f
            val next = current shr 7
            val signBit = (b and 0x40) != 0
            val done = (next == 0 && !signBit) || (next == -1 && signBit)
            out += (if (done) b else b or 0x80).toByte()
            current = next
            if (done) return out.toByteArray()
        }
    }

    fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val result = ByteArray(total)
        var offset = 0
        for (part in parts) {
            part.copyInto(result, offset)
            offset += part.size
        }
        return result
    }

    fun vec(items: List<ByteArray>): ByteArray = concat(uleb(items.size), *items.toTypedArray())
    fun name(text: String): ByteArray = text.encodeToByteArray().let { concat(uleb(it.size), it) }
    fun section(id: Int, payload: ByteArray): ByteArray = concat(byteArrayOf(id.toByte()), uleb(payload.size), payload)
    fun funcType(params: Int): ByteArray = concat(
        byteArrayOf(0x60),
        vec(List(params) { byteArrayOf(0x7f) }),
        vec(listOf(byteArrayOf(0x7f))),
    )
    fun importFunc(mod: String, field: String, typeIdx: Int): ByteArray =
        concat(name(mod), name(field), byteArrayOf(0x00), uleb(typeIdx))
    fun exportItem(field: String, kind: Int, index: Int): ByteArray =
        concat(name(field), byteArrayOf(kind.toByte()), uleb(index))
    fun i32Const(v: Int): ByteArray = concat(byteArrayOf(0x41), sleb(v))

    // Types: 0=(i32,i32)->i32, 1=(i32,i32,i32)->i32, 2=(i32)->i32
    val typeSec = section(1, vec(listOf(funcType(2), funcType(3), funcType(1))))
    // Imports: 0=request_create, 1=request_metadata_copy, 2=request_execute, 3=request_close
    val importSec = section(
        2,
        vec(
            listOf(
                importFunc("ktor_wasi", "request_create", 0),
                importFunc("ktor_wasi", "request_metadata_copy", 1),
                importFunc("ktor_wasi", "request_execute", 2),
                importFunc("ktor_wasi", "request_close", 2),
            ),
        ),
    )
    // Defined function 4: type 0 = (i32, i32) -> i32
    val funcSec = section(3, vec(listOf(uleb(0))))
    val memSec = section(5, vec(listOf(byteArrayOf(0x00, 0x01))))
    val exportSec = section(
        7,
        vec(
            listOf(
                exportItem("memory", 2, 0),
                exportItem("run", 0, 4),
            ),
        ),
    )

    // Locals: param 0 = loopCount, param 1 = offset, local 2 = handle, local 3 = counter
    val bodyBytes = concat(
        byteArrayOf(0x01, 0x02, 0x7f), // 1 local declaration: 2 x i32
        // handle = request_create(metadata.size, 0)
        i32Const(metadata.size),
        i32Const(0),
        byteArrayOf(0x10, 0x00),
        byteArrayOf(0x21, 0x02), // local.set 2
        // request_metadata_copy(handle, 0, metadata.size); drop
        byteArrayOf(0x20, 0x02),
        i32Const(0),
        i32Const(metadata.size),
        byteArrayOf(0x10, 0x01, 0x1a),
        // request_execute(handle); drop
        byteArrayOf(0x20, 0x02),
        byteArrayOf(0x10, 0x02, 0x1a),
        // request_close(handle); drop
        byteArrayOf(0x20, 0x02),
        byteArrayOf(0x10, 0x03, 0x1a),
        // counter = 0; loop { counter++; if (counter < loopCount) br 0 }
        i32Const(0),
        byteArrayOf(0x21, 0x03),
        byteArrayOf(0x03, 0x40), // loop void
        byteArrayOf(0x20, 0x03),
        i32Const(1),
        byteArrayOf(0x6a), // i32.add
        byteArrayOf(0x22, 0x03), // local.tee 3
        byteArrayOf(0x20, 0x00), // local.get 0 (loopCount)
        byteArrayOf(0x48), // i32.lt_s
        byteArrayOf(0x0d, 0x00), // br_if 0
        byteArrayOf(0x0b), // end loop
        // return counter + offset
        byteArrayOf(0x20, 0x03),
        byteArrayOf(0x20, 0x01),
        byteArrayOf(0x6a), // i32.add
        byteArrayOf(0x0b), // end func
    )
    val codeSec = section(10, vec(listOf(concat(uleb(bodyBytes.size), bodyBytes))))
    val dataSec = section(
        11,
        vec(listOf(concat(byteArrayOf(0x00), i32Const(0), byteArrayOf(0x0b), uleb(metadata.size), metadata))),
    )
    return concat(
        byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00),
        typeSec,
        importSec,
        funcSec,
        memSec,
        exportSec,
        codeSec,
        dataSec,
    )
}
