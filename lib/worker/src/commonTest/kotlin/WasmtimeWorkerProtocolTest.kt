package dev.brahmkshatriya.wasmtime.worker

import dev.brahmkshatriya.wasmtime.WasmtimeExtensionStorage
import dev.brahmkshatriya.wasmtime.WasmtimeHttpHeader
import dev.brahmkshatriya.wasmtime.WasmtimeHttpResponse
import dev.brahmkshatriya.wasmtime.WasmtimeLimits
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WasmtimeWorkerProtocolTest {
    @Test
    fun encodeWorkerInitIncludesLimitsStorageAndWasm() {
        val wasm = byteArrayOf(0x00, 0x61, 0x73, 0x6d)
        val limits = WasmtimeLimits(
            maxModuleBytes = 1024,
            maxMemoryBytes = 2_097_152L,
            fuel = 50_000L,
            maxExecutionMillis = 5_000L,
            maxTableElements = 4096L,
            maxHostCallBytes = 65_536,
            maxOutputBytes = 131_072L,
            maxHttpResponseBytes = 262_144,
            maxWasiPollMillis = 250L,
        )
        val withoutStorage = encodeWorkerInit(
            limits = limits,
            maxResultBytes = 1_048_576,
            hasHttpServices = true,
            storage = null,
            wasmBytes = wasm,
        )
        val withStorage = encodeWorkerInit(
            limits = limits,
            maxResultBytes = 1_048_576,
            hasHttpServices = false,
            storage = WasmtimeExtensionStorage(backingPath = "/tmp/ext", readOnly = true),
            wasmBytes = wasm,
        )
        assertTrue(withStorage.size > withoutStorage.size)
        assertContentEquals(wasm, withoutStorage.copyOfRange(withoutStorage.size - wasm.size, withoutStorage.size))
        assertContentEquals(wasm, withStorage.copyOfRange(withStorage.size - wasm.size, withStorage.size))
    }

    @Test
    fun encodeGuestInvokeAndZygoteSpawnHaveExpectedLayout() {
        val invoke = encodeGuestInvoke(methodId = 7, arguments = byteArrayOf(1, 2, 3))
        assertEquals(11, invoke.size)
        assertEquals(7, invoke[3].toInt())
        assertEquals(3, invoke[7].toInt())
        assertContentEquals(byteArrayOf(1, 2, 3), invoke.copyOfRange(8, 11))

        val spawn = encodeZygoteSpawn(
            workerPort = 12345,
            workerToken = "tok",
            extensionName = "Demo",
            extensionId = "demo.id",
        )
        assertTrue(spawn.size > 16)
    }

    @Test
    fun decodeGuestInvokeErrorHandlesNullableStackTrace() {
        val type = "DemoError".encodeToByteArray()
        val msg = "failed".encodeToByteArray()
        val withoutStack = buildErrorFrame(type, msg, stack = null)
        val decoded1 = decodeGuestInvokeError(withoutStack)
        assertEquals("DemoError", decoded1.remoteType)
        assertEquals("failed", decoded1.message)
        assertNull(decoded1.stackTrace)

        val withStack = buildErrorFrame(type, msg, stack = "at guest:1".encodeToByteArray())
        val decoded2 = decodeGuestInvokeError(withStack)
        assertEquals("DemoError", decoded2.remoteType)
        assertEquals("failed", decoded2.message)
        assertEquals("at guest:1", decoded2.stackTrace)
    }

    @Test
    fun encodeHostHttpResponseAndErrorSerializeHeadersAndBody() {
        val resp = WasmtimeHttpResponse(
            statusCode = 200,
            headers = listOf(WasmtimeHttpHeader("Content-Type", "text/plain")),
            body = "hello".encodeToByteArray(),
        )
        val encoded = encodeHostHttpResponse(resp)
        assertTrue(encoded.size > 20)

        val err = encodeHostHttpError(HOST_ERROR_PERMISSION_DENIED, "denied")
        assertEquals(HOST_ERROR_PERMISSION_DENIED, err[0])
        assertEquals("denied", err.copyOfRange(5, err.size).decodeToString())
    }

    @Test
    fun decodeZygoteSpawnOkReadsBigEndianPid() {
        val buf = byteArrayOf(0, 0, 0, 0, 0, 0, 0x12, 0x34)
        assertEquals(0x1234L, decodeZygoteSpawnOk(buf))
    }

    private fun buildErrorFrame(type: ByteArray, msg: ByteArray, stack: ByteArray?): ByteArray {
        val total = 4 + type.size + 4 + msg.size + 1 + (stack?.let { 4 + it.size } ?: 0)
        val out = ByteArray(total)
        var pos = 0
        pos = writeField(out, pos, type)
        pos = writeField(out, pos, msg)
        if (stack == null) {
            out[pos] = 0
        } else {
            out[pos] = 1
            writeField(out, pos + 1, stack)
        }
        return out
    }

    private fun writeField(out: ByteArray, offset: Int, data: ByteArray): Int {
        out[offset] = (data.size ushr 24).toByte()
        out[offset + 1] = (data.size ushr 16).toByte()
        out[offset + 2] = (data.size ushr 8).toByte()
        out[offset + 3] = data.size.toByte()
        data.copyInto(out, destinationOffset = offset + 4)
        return offset + 4 + data.size
    }
}
