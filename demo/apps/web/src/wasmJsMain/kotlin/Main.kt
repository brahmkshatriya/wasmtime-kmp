package dev.brahmkshatriya.wasmtime.demo

import androidx.compose.ui.window.ComposeViewport

fun main() {
    ComposeViewport(viewportContainerId = "webApp") {
        DemoApp("wasmtime-kmp-demo/plugins")
    }
}
