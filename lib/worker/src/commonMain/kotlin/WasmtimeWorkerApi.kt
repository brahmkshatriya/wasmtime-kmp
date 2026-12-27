package dev.brahmkshatriya.wasmtime.worker

import dev.brahmkshatriya.wasmtime.WASMTIME_EXTENSION_API_VERSION
import dev.brahmkshatriya.wasmtime.WasmtimeExtensionCapability
import dev.brahmkshatriya.wasmtime.WasmtimeExtensionLogger
import dev.brahmkshatriya.wasmtime.WasmtimeExtensionManifest
import dev.brahmkshatriya.wasmtime.WasmtimeExtensionTransport
import dev.brahmkshatriya.wasmtime.WasmtimeHostServices
import dev.brahmkshatriya.wasmtime.WasmtimeLimits
import dev.brahmkshatriya.wasmtime.WasmtimeLoadedExtension
import dev.brahmkshatriya.wasmtime.WasmtimeRuntime
import dev.brahmkshatriya.wasmtime.loadWasmtimeExtension
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Configuration for [WasmtimeProcessWorkerPool].
 *
 * Out-of-process worker isolation is opt-in and runs each Wasm extension in its own lightweight
 * OS subprocess on desktop native targets (Linux x64/ARM64, macOS ARM64, Windows x64). On other
 * targets (Android, iOS, JVM, WasmJS), [WasmtimeProcessWorkerPool] transparently falls back to
 * in-process [loadWasmtimeExtension].
 */
data class WasmtimeWorkerConfig(
    /** Prefix prepended to worker process names in process monitors (e.g. `"echo-"` -> `"echo-MyExt"`). */
    val processNamePrefix: String = "wasmtime-",
    /** Process name used for the optional shared POSIX zygote process. */
    val zygoteProcessName: String = "${processNamePrefix}zygote",
    /**
     * Enables POSIX `fork()` zygote Copy-on-Write sharing of compiled open-world runtime modules on
     * Linux and macOS. Ignored on Windows, where workers always spawn directly.
     */
    val useZygote: Boolean = true,
    /**
     * Optional directory containing `runtime.tsv` and open-world `.wasm` runtime modules on disk.
     * When omitted and a [WasmtimeRuntime] is supplied to [WasmtimeProcessWorkerPool.loadExtension],
     * the runtime modules are materialized once into [cacheDirectory].
     */
    val runtimeDirectory: String? = null,
    /**
     * Optional cache directory for extracting the embedded `wasmtime-kmp-worker` binary and
     * materializing in-memory [WasmtimeRuntime] bundles. Uses the platform cache directory if null.
     */
    val cacheDirectory: String? = null,
    /** Optional explicit path to an external `wasmtime-kmp-worker` executable. */
    val workerExecutablePath: String? = null,
    /** Optional executable name to look up next to the host binary before extracting the embedded worker. */
    val siblingWorkerName: String? = null,
    /** Falls back to in-process [loadWasmtimeExtension] when process isolation is unavailable or fails to start. */
    val fallbackInProcess: Boolean = true,
    /** Optional logger for worker startup, zygote, and fallback diagnostics. */
    val logger: WasmtimeExtensionLogger? = null,
)

/**
 * Manages isolated out-of-process Wasmtime extension workers (and an optional POSIX zygote).
 *
 * Call [close] when the host application shuts down to terminate any idle zygote process.
 */
class WasmtimeProcessWorkerPool(
    val config: WasmtimeWorkerConfig = WasmtimeWorkerConfig(),
) : AutoCloseable {
    private val backend: PlatformWasmtimeWorkerPool = createPlatformWasmtimeWorkerPool(config)
    private val fallbackRuntimeMutex = Mutex()
    private var cachedFallbackRuntime: WasmtimeRuntime? = null

    /** True on desktop native targets where isolated worker subprocesses are supported. */
    val isProcessIsolationSupported: Boolean
        get() = backend.isSupported

    /**
     * Loads a typed extension inside an isolated worker subprocess when supported, or falls back to
     * in-process [loadWasmtimeExtension] when [WasmtimeWorkerConfig.fallbackInProcess] is enabled.
     *
     * Pass [runtimeLoader] instead of eager [runtime] when [WasmtimeWorkerConfig.runtimeDirectory]
     * is set so the host process never loads open-world runtime `.wasm` bytes into its own heap
     * unless in-process fallback is needed.
     */
    suspend fun <T> loadExtension(
        wasm: ByteArray,
        extensionId: String = "",
        extensionName: String = extensionId,
        runtime: WasmtimeRuntime? = null,
        runtimeLoader: (suspend () -> WasmtimeRuntime?)? = null,
        manifest: WasmtimeExtensionManifest? = null,
        services: WasmtimeHostServices = WasmtimeHostServices(),
        limits: WasmtimeLimits = WasmtimeLimits(),
        maxArgumentBytes: Int = limits.maxHostCallBytes,
        maxResultBytes: Int = 16 * 1024 * 1024,
        proxyFactory: (WasmtimeExtensionTransport) -> T,
    ): WasmtimeLoadedExtension<T> {
        validateWorkerExtensionRequest(wasm, manifest, services, limits)
        val effectiveId = extensionId.ifBlank { manifest?.id.orEmpty() }
        val effectiveName = extensionName.ifBlank { manifest?.name ?: effectiveId }

        if (backend.isSupported) {
            val runtimeForWorker = if (config.runtimeDirectory.isNullOrBlank()) {
                runtime ?: resolveFallbackRuntime(runtimeLoader)
            } else {
                runtime
            }
            val loaded = backend.tryLoadExtension(
                wasm = wasm,
                extensionId = effectiveId,
                extensionName = effectiveName,
                runtime = runtimeForWorker,
                manifest = manifest,
                services = services,
                limits = limits,
                maxArgumentBytes = maxArgumentBytes,
                maxResultBytes = maxResultBytes,
                proxyFactory = proxyFactory,
            )
            if (loaded != null) return loaded
            check(config.fallbackInProcess) {
                "Failed to start isolated Wasmtime worker process for '$effectiveName' ($effectiveId)"
            }
        } else {
            check(config.fallbackInProcess) {
                "Isolated Wasmtime worker processes are not supported on this platform"
            }
        }

        val fallbackRuntime = runtime ?: resolveFallbackRuntime(runtimeLoader)
        return loadWasmtimeExtension(
            wasm = wasm,
            runtime = fallbackRuntime,
            manifest = manifest,
            services = services,
            limits = limits,
            maxArgumentBytes = maxArgumentBytes,
            maxResultBytes = maxResultBytes,
            proxyFactory = proxyFactory,
        )
    }

    override fun close() {
        backend.close()
    }

    private suspend fun resolveFallbackRuntime(
        runtimeLoader: (suspend () -> WasmtimeRuntime?)?,
    ): WasmtimeRuntime? {
        if (runtimeLoader == null) return null
        return fallbackRuntimeMutex.withLock {
            cachedFallbackRuntime ?: runtimeLoader()?.also { cachedFallbackRuntime = it }
        }
    }
}

internal interface PlatformWasmtimeWorkerPool {
    val isSupported: Boolean

    suspend fun <T> tryLoadExtension(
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
    ): WasmtimeLoadedExtension<T>?

    fun close()
}

internal expect fun createPlatformWasmtimeWorkerPool(
    config: WasmtimeWorkerConfig,
): PlatformWasmtimeWorkerPool

private fun validateWorkerExtensionRequest(
    wasm: ByteArray,
    manifest: WasmtimeExtensionManifest?,
    services: WasmtimeHostServices,
    limits: WasmtimeLimits,
) {
    require(wasm.isNotEmpty()) { "wasm must not be empty" }
    require(limits.maxModuleBytes == 0 || wasm.size <= limits.maxModuleBytes) {
        "wasm module is too large: ${wasm.size} > ${limits.maxModuleBytes} bytes"
    }
    if (manifest == null) return
    require(manifest.apiVersion == WASMTIME_EXTENSION_API_VERSION) {
        "unsupported Wasmtime extension API version ${manifest.apiVersion}; host supports $WASMTIME_EXTENSION_API_VERSION"
    }
    val missing = manifest.capabilities.filterNot { capability ->
        hasCapability(capability, services)
    }
    require(missing.isEmpty()) {
        "extension ${manifest.id} requires host capabilities that were not granted: ${missing.joinToString()}"
    }
}

private fun hasCapability(
    capability: WasmtimeExtensionCapability,
    services: WasmtimeHostServices,
): Boolean = when (capability) {
    WasmtimeExtensionCapability.Http -> services.http != null
    WasmtimeExtensionCapability.WebSockets -> services.webSocket != null
    WasmtimeExtensionCapability.Tcp,
    WasmtimeExtensionCapability.Udp -> services.sockets != null
    WasmtimeExtensionCapability.PersistentStorage,
    WasmtimeExtensionCapability.CacheStorage,
    WasmtimeExtensionCapability.TemporaryStorage -> services.storage != null
    WasmtimeExtensionCapability.Credentials ->
        (services.http != null || services.webSocket != null) && services.credentials != null
    WasmtimeExtensionCapability.Logging -> services.logger != null
    WasmtimeExtensionCapability.Streaming -> services.resources != null
    WasmtimeExtensionCapability.HostResources -> services.remoteResources != null
}
