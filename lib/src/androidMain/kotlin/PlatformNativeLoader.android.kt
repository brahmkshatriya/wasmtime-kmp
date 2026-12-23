package dev.brahmkshatriya.wasmtime.internal

import java.io.File

internal actual object PlatformNativeLoader {
    actual fun load() {
        System.loadLibrary("wasmtime_kmp")
    }

    actual fun cacheDirectory(): String? =
        System.getProperty("wasmtime.kmp.cacheDir")
            ?.takeIf(String::isNotBlank)
            ?: System.getProperty("java.io.tmpdir")
                ?.takeIf(String::isNotBlank)
                ?.let { File(it, "wasmtime-kmp").absolutePath }
}
