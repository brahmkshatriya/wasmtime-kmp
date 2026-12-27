package dev.brahmkshatriya.wasmtime.worker

import dev.brahmkshatriya.wasmtime.WasmtimeExtensionManifest
import dev.brahmkshatriya.wasmtime.WasmtimeExtensionTransport
import dev.brahmkshatriya.wasmtime.WasmtimeHostServices
import dev.brahmkshatriya.wasmtime.WasmtimeLimits
import dev.brahmkshatriya.wasmtime.WasmtimeLoadedExtension
import dev.brahmkshatriya.wasmtime.WasmtimeRuntime

internal actual fun createPlatformWasmtimeWorkerPool(
    config: WasmtimeWorkerConfig,
): PlatformWasmtimeWorkerPool = FallbackWasmtimeWorkerPool

private object FallbackWasmtimeWorkerPool : PlatformWasmtimeWorkerPool {
    override val isSupported: Boolean = false

    override suspend fun <T> tryLoadExtension(
        wasm: ByteArray,
        extensionId: String,
        extensionName: String,
        runtime: WasmtimeRuntime?,
        manifest: WasmtimeExtensionManifest?,
        services: WasmtimeHostServices,
        limits: WasmtimeLimits,
        maxArgumentBytes: Int,
        maxResultBytes: Int,
        proxyFactory: (WasmtimeExtensionTransport) -> T,
    ): WasmtimeLoadedExtension<T>? = null

    override fun close() {}
}
