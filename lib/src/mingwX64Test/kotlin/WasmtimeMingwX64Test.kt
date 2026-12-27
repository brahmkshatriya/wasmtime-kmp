@file:OptIn(ExperimentalForeignApi::class)

package dev.brahmkshatriya.wasmtime

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fwrite
import platform.windows.CreateDirectoryA
import platform.windows.DeleteFileA
import platform.windows.FindClose
import platform.windows.FindFirstFileA
import platform.windows.FindNextFileA
import platform.windows.GetCurrentProcessId
import platform.windows.GetTempPathA
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.MAX_PATH
import platform.windows.RemoveDirectoryA
import platform.windows.SetEnvironmentVariableA
import platform.windows.WIN32_FIND_DATAA
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WasmtimeMingwX64Test {
    private val addWasm = byteArrayOf(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00,
        0x01, 0x07, 0x01, 0x60, 0x02, 0x7f, 0x7f, 0x01,
        0x7f, 0x03, 0x02, 0x01, 0x00, 0x07, 0x07, 0x01,
        0x03, 0x61, 0x64, 0x64, 0x00, 0x00, 0x0a, 0x09,
        0x01, 0x07, 0x00, 0x20, 0x00, 0x20, 0x01, 0x6a,
        0x0b,
    )

    @Test
    fun loadsAndCallsWasm() {
        val randomWasm = byteArrayOf(
            0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00,
            0x01, 0x07, 0x01, 0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7f,
            0x02, 0x25, 0x01, 0x16,
            0x77, 0x61, 0x73, 0x69, 0x5f, 0x73, 0x6e, 0x61, 0x70, 0x73, 0x68,
            0x6f, 0x74, 0x5f, 0x70, 0x72, 0x65, 0x76, 0x69, 0x65, 0x77, 0x31,
            0x0a, 0x72, 0x61, 0x6e, 0x64, 0x6f, 0x6d, 0x5f, 0x67, 0x65, 0x74,
            0x00, 0x00,
            0x03, 0x02, 0x01, 0x00,
            0x05, 0x03, 0x01, 0x00, 0x01,
            0x07, 0x13, 0x02,
            0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00,
            0x06, 0x72, 0x61, 0x6e, 0x64, 0x6f, 0x6d, 0x00, 0x01,
            0x0a, 0x0a, 0x01, 0x08, 0x00, 0x20, 0x00, 0x20, 0x01, 0x10, 0x00, 0x0b,
        )
        val randomInstance = Wasmtime.load(randomWasm, limits = WasmtimeLimits(fuel = 1_000_000))
        try {
            assertEquals(0, randomInstance.callI32("random", 0, 32))
        } finally {
            randomInstance.close()
        }

        val instance = Wasmtime.load(
            addWasm,
            limits = WasmtimeLimits(fuel = 1_000_000),
            storage = WasmtimeStorage(backingPath = "wasmtime-mingw-storage"),
        )
        try {
            assertEquals(42, instance.callI32("add", 20, 22))
        } finally {
            instance.close()
        }
    }

    @Test
    fun cachesCompiledModulesAndRejectsCacheStorageOverlap() {
        val tempRoot = windowsTempDir().trimEnd('\\', '/')
        val cacheRoot = "$tempRoot\\wasmtime-kmp-mingw-cache-${GetCurrentProcessId()}"
        val modulesDir = "$cacheRoot\\modules-v1"
        CreateDirectoryA(cacheRoot, null)
        assertTrue(SetEnvironmentVariableA("WASMTIME_KMP_CACHE_DIR", cacheRoot) != 0)
        try {
            val first = Wasmtime.compile(addWasm)
            try {
                val instance = first.instantiate(limits = WasmtimeLimits(fuel = 1_000_000))
                try {
                    assertEquals(42, instance.callI32("add", 20, 22))
                } finally {
                    instance.close()
                }
            } finally {
                first.close()
            }

            val cachedFiles = listCwasmFiles(modulesDir)
            assertEquals(1, cachedFiles.size, "Expected one .cwasm cache file in $modulesDir")
            val cacheFile = cachedFiles.single()
            val originalSize = fileSize(cacheFile)
            assertTrue(originalSize > 16, "Expected non-trivial .cwasm size, got $originalSize")

            // Corrupt the cache file and verify self-healing recompiles and replaces it.
            writeTextFile(cacheFile, "corrupt")
            assertEquals(7L, fileSize(cacheFile))

            val healed = Wasmtime.compile(addWasm)
            try {
                val instance = healed.instantiate(limits = WasmtimeLimits(fuel = 1_000_000))
                try {
                    assertEquals(9, instance.callI32("add", 4, 5))
                } finally {
                    instance.close()
                }
            } finally {
                healed.close()
            }
            assertEquals(originalSize, fileSize(cacheFile))

            // Guest storage overlapping the module cache must be rejected.
            assertFailsWith<IllegalStateException> {
                Wasmtime.load(
                    addWasm,
                    limits = WasmtimeLimits(fuel = 1_000_000),
                    storage = WasmtimeStorage(backingPath = cacheRoot.replace('\\', '/').uppercase()),
                ).close()
            }
        } finally {
            SetEnvironmentVariableA("WASMTIME_KMP_CACHE_DIR", null)
            listCwasmFiles(modulesDir).forEach { DeleteFileA(it) }
            RemoveDirectoryA(modulesDir)
            RemoveDirectoryA(cacheRoot)
        }
    }

    private fun windowsTempDir(): String = memScoped {
        val buf = allocArray<ByteVar>(MAX_PATH + 1)
        val len = GetTempPathA((MAX_PATH + 1).convert(), buf)
        assertTrue(len > 0u, "GetTempPathA failed")
        buf.toKString()
    }

    private fun listCwasmFiles(directory: String): List<String> = memScoped {
        val data = alloc<WIN32_FIND_DATAA>()
        val handle = FindFirstFileA("$directory\\*.cwasm", data.ptr)
        if (handle == INVALID_HANDLE_VALUE) return emptyList()
        val results = mutableListOf<String>()
        try {
            do {
                results += "$directory\\${data.cFileName.toKString()}"
            } while (FindNextFileA(handle, data.ptr) != 0)
        } finally {
            FindClose(handle)
        }
        results
    }

    private fun fileSize(path: String): Long = memScoped {
        val data = alloc<WIN32_FIND_DATAA>()
        val handle = FindFirstFileA(path, data.ptr)
        if (handle == INVALID_HANDLE_VALUE) return -1L
        try {
            (data.nFileSizeHigh.toLong() shl 32) or (data.nFileSizeLow.toLong() and 0xffffffffL)
        } finally {
            FindClose(handle)
        }
    }

    private fun writeTextFile(path: String, text: String) {
        val bytes = text.encodeToByteArray()
        val fp = fopen(path, "wb") ?: error("Failed to open $path for writing")
        try {
            bytes.usePinned { pinned ->
                assertEquals(bytes.size.toULong(), fwrite(pinned.addressOf(0), 1u, bytes.size.convert(), fp))
            }
        } finally {
            fclose(fp)
        }
    }
}
