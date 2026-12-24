import com.android.build.api.variant.KotlinMultiplatformAndroidComponentsExtension
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.tasks.TaskProvider
import org.gradle.jvm.tasks.Jar

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKMPLibrary)
    `maven-publish`
}

group = property("GROUP").toString()
version = providers.gradleProperty("VERSION")
    .orElse(providers.environmentVariable("WASMTIME_KMP_VERSION"))
    .orElse("unspecified")
    .get()

val slimWasmtimeLinux = project.file("src/native/.deps/slim/x86_64-linux/lib/libwasmtime.a")
val slimWasmtimeLinuxArm64 = project.file("src/native/.deps/slim/aarch64-linux/lib/libwasmtime.a")
val slimWasmtimeWindowsX64 = project.file("src/native/.deps/slim/x86_64-windows-gnu/lib/libwasmtime.a")
val slimWasmtimeMacosArm64 = project.file("src/native/.deps/slim/aarch64-macos/lib/libwasmtime.a")
val slimWasmtimeIosArm64 = project.file("src/native/.deps/slim/aarch64-ios/lib/libwasmtime.a")
val slimWasmtimeIosSimulatorArm64 = project.file("src/native/.deps/slim/aarch64-ios-sim/lib/libwasmtime.a")
val slimWasmtimeAndroidArm64 = project.file("src/native/.deps/slim/aarch64-android/lib/libwasmtime.a")
val slimWasmtimeAndroidX64 = project.file("src/native/.deps/slim/x86_64-android/lib/libwasmtime.a")
val wasmtimeVersion = providers.environmentVariable("WASMTIME_VERSION").orElse("51.0.0")
val wasmtimeRustVersion = providers.environmentVariable("WASMTIME_RUST_VERSION").orElse("1.97.0")
val useFullWasmtime = providers.environmentVariable("WASMTIME_USE_FULL").orElse("0")
val wasmtimeBash = providers.environmentVariable("WASMTIME_BASH").orElse("bash")
val wasmtimeOptLevel = providers.environmentVariable("WASMTIME_OPT_LEVEL").orElse("s")
val wasmtimeCompilerOptLevel = providers.environmentVariable("WASMTIME_COMPILER_OPT_LEVEL").orElse("3")
val wasmtimeParallelCompilation = providers.environmentVariable("WASMTIME_FEATURE_PARALLEL_COMPILATION").orElse("ON")
val wasmtimeUnwindTables = providers.environmentVariable("WASMTIME_UNWIND_TABLES").orElse("0")
val usePrebuiltLinuxArm64 = providers.gradleProperty("wasmtimeLinuxArm64Prebuilt")
    .map(String::toBoolean)
    .orElse(false)

val buildSlimWasmtimeLinux = tasks.register<Exec>("buildSlimWasmtimeLinux") {
    description = "Build the compact Wasmtime static archive for Linux x64."
    workingDir(rootProject.projectDir)
    commandLine(wasmtimeBash.get(), project.file("src/native/build-slim-wasmtime.sh"), "linux-x64")
    inputs.file(project.file("src/native/build-slim-wasmtime.sh"))
    inputs.property("wasmtimeVersion", wasmtimeVersion)
    inputs.property("rustVersion", wasmtimeRustVersion)
    inputs.property("optLevel", wasmtimeOptLevel)
    inputs.property("compilerOptLevel", wasmtimeCompilerOptLevel)
    inputs.property("parallelCompilation", wasmtimeParallelCompilation)
    inputs.property("unwindTables", wasmtimeUnwindTables)
    outputs.files(slimWasmtimeLinux, slimWasmtimeLinux.resolveSibling("build.stamp"))
}

val buildSlimWasmtimeLinuxArm64 = tasks.register<Exec>("buildSlimWasmtimeLinuxArm64") {
    description = "Build the compact Wasmtime static archive for Linux ARM64."
    workingDir(rootProject.projectDir)
    commandLine(wasmtimeBash.get(), project.file("src/native/build-slim-wasmtime.sh"), "linux-arm64")
    inputs.file(project.file("src/native/build-slim-wasmtime.sh"))
    inputs.property("wasmtimeVersion", wasmtimeVersion)
    inputs.property("rustVersion", wasmtimeRustVersion)
    inputs.property("optLevel", wasmtimeOptLevel)
    inputs.property("compilerOptLevel", wasmtimeCompilerOptLevel)
    inputs.property("parallelCompilation", wasmtimeParallelCompilation)
    inputs.property("unwindTables", wasmtimeUnwindTables)
    outputs.files(slimWasmtimeLinuxArm64, slimWasmtimeLinuxArm64.resolveSibling("build.stamp"))
}

val buildSlimWasmtimeWindows = tasks.register<Exec>("buildSlimWasmtimeWindows") {
    description = "Build the compact Wasmtime static archive for Windows x64."
    workingDir(rootProject.projectDir)
    commandLine(wasmtimeBash.get(), project.file("src/native/build-slim-wasmtime.sh"), "windows-x64")
    inputs.file(project.file("src/native/build-slim-wasmtime.sh"))
    inputs.property("wasmtimeVersion", wasmtimeVersion)
    inputs.property("rustVersion", wasmtimeRustVersion)
    inputs.property("optLevel", wasmtimeOptLevel)
    inputs.property("compilerOptLevel", wasmtimeCompilerOptLevel)
    inputs.property("parallelCompilation", wasmtimeParallelCompilation)
    inputs.property("unwindTables", wasmtimeUnwindTables)
    outputs.files(slimWasmtimeWindowsX64, slimWasmtimeWindowsX64.resolveSibling("build.stamp"))
}


val buildSlimWasmtimeMacosArm64 = tasks.register<Exec>("buildSlimWasmtimeMacosArm64") {
    description = "Build the compact Wasmtime static archive for macOS ARM64."
    workingDir(rootProject.projectDir)
    commandLine(wasmtimeBash.get(), project.file("src/native/build-slim-wasmtime.sh"), "macos-arm64")
    inputs.file(project.file("src/native/build-slim-wasmtime.sh"))
    inputs.property("wasmtimeVersion", wasmtimeVersion)
    inputs.property("rustVersion", wasmtimeRustVersion)
    inputs.property("optLevel", wasmtimeOptLevel)
    inputs.property("compilerOptLevel", wasmtimeCompilerOptLevel)
    inputs.property("parallelCompilation", wasmtimeParallelCompilation)
    inputs.property("unwindTables", wasmtimeUnwindTables)
    outputs.files(slimWasmtimeMacosArm64, slimWasmtimeMacosArm64.resolveSibling("build.stamp"))
}

val buildSlimWasmtimeIosArm64 = tasks.register<Exec>("buildSlimWasmtimeIosArm64") {
    description = "Build the compact Wasmtime static archive for iOS ARM64."
    workingDir(rootProject.projectDir)
    commandLine(wasmtimeBash.get(), project.file("src/native/build-slim-wasmtime.sh"), "ios-arm64")
    inputs.file(project.file("src/native/build-slim-wasmtime.sh"))
    inputs.property("wasmtimeVersion", wasmtimeVersion)
    inputs.property("rustVersion", wasmtimeRustVersion)
    inputs.property("optLevel", wasmtimeOptLevel)
    inputs.property("compilerOptLevel", wasmtimeCompilerOptLevel)
    inputs.property("parallelCompilation", wasmtimeParallelCompilation)
    inputs.property("unwindTables", wasmtimeUnwindTables)
    outputs.files(slimWasmtimeIosArm64, slimWasmtimeIosArm64.resolveSibling("build.stamp"))
}

val buildSlimWasmtimeIosSimulatorArm64 = tasks.register<Exec>("buildSlimWasmtimeIosSimulatorArm64") {
    description = "Build the compact Wasmtime static archive for iOS Simulator ARM64."
    workingDir(rootProject.projectDir)
    commandLine(wasmtimeBash.get(), project.file("src/native/build-slim-wasmtime.sh"), "ios-simulator-arm64")
    inputs.file(project.file("src/native/build-slim-wasmtime.sh"))
    inputs.property("wasmtimeVersion", wasmtimeVersion)
    inputs.property("rustVersion", wasmtimeRustVersion)
    inputs.property("optLevel", wasmtimeOptLevel)
    inputs.property("compilerOptLevel", wasmtimeCompilerOptLevel)
    inputs.property("parallelCompilation", wasmtimeParallelCompilation)
    inputs.property("unwindTables", wasmtimeUnwindTables)
    outputs.files(slimWasmtimeIosSimulatorArm64, slimWasmtimeIosSimulatorArm64.resolveSibling("build.stamp"))
}

val buildSlimWasmtimeAndroidArm64 = tasks.register<Exec>("buildSlimWasmtimeAndroidArm64") {
    description = "Build the compact Wasmtime static archive for Android ARM64."
    workingDir(rootProject.projectDir)
    commandLine(wasmtimeBash.get(), project.file("src/native/build-slim-wasmtime.sh"), "android-arm64")
    inputs.file(project.file("src/native/build-slim-wasmtime.sh"))
    inputs.property("wasmtimeVersion", wasmtimeVersion)
    inputs.property("rustVersion", wasmtimeRustVersion)
    inputs.property("optLevel", wasmtimeOptLevel)
    inputs.property("compilerOptLevel", wasmtimeCompilerOptLevel)
    inputs.property("parallelCompilation", wasmtimeParallelCompilation)
    inputs.property("unwindTables", wasmtimeUnwindTables)
    outputs.files(slimWasmtimeAndroidArm64, slimWasmtimeAndroidArm64.resolveSibling("build.stamp"))
}

val buildSlimWasmtimeAndroidX64 = tasks.register<Exec>("buildSlimWasmtimeAndroidX64") {
    description = "Build the compact Wasmtime static archive for Android x86_64."
    workingDir(rootProject.projectDir)
    commandLine(wasmtimeBash.get(), project.file("src/native/build-slim-wasmtime.sh"), "android-x86_64")
    inputs.file(project.file("src/native/build-slim-wasmtime.sh"))
    inputs.property("wasmtimeVersion", wasmtimeVersion)
    inputs.property("rustVersion", wasmtimeRustVersion)
    inputs.property("optLevel", wasmtimeOptLevel)
    inputs.property("compilerOptLevel", wasmtimeCompilerOptLevel)
    inputs.property("parallelCompilation", wasmtimeParallelCompilation)
    inputs.property("unwindTables", wasmtimeUnwindTables)
    outputs.files(slimWasmtimeAndroidX64, slimWasmtimeAndroidX64.resolveSibling("build.stamp"))
}

val buildSlimWasmtimeAndroid = tasks.register("buildSlimWasmtimeAndroid") {
    group = "build"
    description = "Build compact Wasmtime archives for both Android ABIs."
    dependsOn(buildSlimWasmtimeAndroidArm64, buildSlimWasmtimeAndroidX64)
}

tasks.register("buildSlimWasmtime") {
    group = "build"
    description = "Build compact Wasmtime archives for all native targets."
    dependsOn(buildSlimWasmtimeLinux, buildSlimWasmtimeLinuxArm64, buildSlimWasmtimeWindows, buildSlimWasmtimeAndroid)
    if (System.getProperty("os.name").lowercase().contains("mac")) {
        dependsOn(buildSlimWasmtimeMacosArm64, buildSlimWasmtimeIosArm64, buildSlimWasmtimeIosSimulatorArm64)
    }
}

fun org.gradle.api.Task.trackOptionalSlimArchive(file: File) {
    inputs.files(providers.provider { listOf(file, file.resolveSibling("build.stamp")).filter(File::isFile) })
    inputs.property("wasmtimeUseFull", useFullWasmtime)
    inputs.property("wasmtimeVersion", wasmtimeVersion)
}

val nativeBridgeCoreFiles = listOf(
    "src/native/wasmtime_kmp.h",
    "src/native/wasmtime_kmp_internal.h",
    "src/native/wasmtime_kmp_sha256.c",
    "src/native/wasmtime_kmp_cache.c",
    "src/native/wasmtime_kmp_epoch.c",
    "src/native/wasmtime_kmp_http.c",
    "src/native/wasmtime_kmp_host_imports.c",
    "src/native/wasmtime_kmp_runtime.c",
    "src/native/wasmtime_kmp_calls.c",
    "src/native/wasi_lite.h",
    "src/native/wasi_lite.c",
).map(project::file)

val nativeBridgeJniFiles = nativeBridgeCoreFiles + listOf(
    "src/native/wasmtime_kmp_jni.map",
    "src/native/wasmtime_kmp_no_eh.lds",
    "src/native/wasmtime_kmp_jni_internal.h",
    "src/native/wasmtime_kmp_jni_support.c",
    "src/native/wasmtime_kmp_jni.c",
).map(project::file)

val generatedWasmJsDir = layout.buildDirectory.dir("generated/wasmJsSources/kotlin")
val generateWasmJsScripts = tasks.register("generateWasmJsScripts") {
    description = "Embed standalone wasmJs host runtime and extension worker JS files as Kotlin constants."
    val hostScript = project.file("src/wasmJsMain/js/wasmtime_host_runtime.js")
    val workerScript = project.file("src/wasmJsMain/js/wasmtime_extension_worker.js")
    inputs.files(hostScript, workerScript)
    outputs.dir(generatedWasmJsDir)
    doLast {
        fun kotlinStringLiteral(text: String): String = buildString(text.length + 32) {
            append('"')
            for (ch in text) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '$' -> append("\\$")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
            append('"')
        }
        val outFile = generatedWasmJsDir.get().asFile
            .resolve("dev/brahmkshatriya/wasmtime/WasmJsScripts.kt")
        outFile.parentFile.mkdirs()
        outFile.writeText(
            buildString {
                appendLine("package dev.brahmkshatriya.wasmtime")
                appendLine()
                append("internal const val WASM_JS_HOST_SOURCE: String = ")
                appendLine(kotlinStringLiteral(hostScript.readText().trim()))
                appendLine()
                append("internal const val WASM_JS_EXTENSION_WORKER_SOURCE: String = ")
                appendLine(kotlinStringLiteral(workerScript.readText().trim()))
            },
        )
    }
}

tasks.register<Exec>("buildLinuxNativeBridge") {
    description = "Build the native Wasmtime C bridge archive for Linux x64."
    if (useFullWasmtime.get() != "1") {
        dependsOn(buildSlimWasmtimeLinux)
    }
    workingDir(rootProject.projectDir)
    commandLine(wasmtimeBash.get(), project.file("src/native/build.sh"), "linux-x64")
    inputs.files(project.file("src/native/build.sh"), nativeBridgeCoreFiles)
    trackOptionalSlimArchive(slimWasmtimeLinux)
    outputs.files(layout.buildDirectory.file("native/linuxX64/libwasmtime_kmp_bridge.a"), layout.buildDirectory.file("native/linuxX64/libwasmtime.a"))
}

tasks.register<Exec>("buildLinuxArm64NativeBridge") {
    description = "Build the native Wasmtime C bridge archive for Linux ARM64."
    if (!usePrebuiltLinuxArm64.get() && useFullWasmtime.get() != "1") {
        dependsOn(buildSlimWasmtimeLinuxArm64)
    }
    onlyIf("Linux ARM64 native archives were not supplied by the ARM64 CI builder") {
        !usePrebuiltLinuxArm64.get()
    }
    workingDir(rootProject.projectDir)
    commandLine(wasmtimeBash.get(), project.file("src/native/build.sh"), "linux-arm64")
    inputs.files(project.file("src/native/build.sh"), nativeBridgeCoreFiles)
    trackOptionalSlimArchive(slimWasmtimeLinuxArm64)
    outputs.files(
        layout.buildDirectory.file("native/linuxArm64/libwasmtime_kmp_bridge.a"),
        layout.buildDirectory.file("native/linuxArm64/libwasmtime.a"),
    )
}

val buildWindowsNativeBridge = tasks.register<Exec>("buildWindowsNativeBridge") {
    description = "Build the native Wasmtime C bridge archive for Windows x64."
    // The official Windows C-API static archive is MSVC-targeted; the Kotlin/Native
    // mingwX64 backend uses our GNU-targeted compact archive even when USE_FULL is set.
    dependsOn(buildSlimWasmtimeWindows)
    workingDir(rootProject.projectDir)
    commandLine(wasmtimeBash.get(), project.file("src/native/build.sh"), "windows-x64")
    inputs.files(
        project.file("src/native/build.sh"),
        nativeBridgeCoreFiles,
        project.file("src/native/windows_compat.h"),
        project.file("src/native/windows_compat.c"),
    )
    trackOptionalSlimArchive(slimWasmtimeWindowsX64)
    outputs.files(
        layout.buildDirectory.file("native/mingwX64/libwasmtime_kmp_bridge.a"),
        layout.buildDirectory.file("native/mingwX64/libwasmtime.a"),
    )
}

fun registerAppleNativeBridge(name: String, command: String, archive: File, outputTarget: String, slimTask: TaskProvider<Exec>) =
    tasks.register<Exec>(name) {
        description = "Build the native Wasmtime C bridge archive for $command."
        if (useFullWasmtime.get() != "1" || command.startsWith("ios-")) dependsOn(slimTask)
        workingDir(rootProject.projectDir)
        commandLine(wasmtimeBash.get(), project.file("src/native/build.sh"), command)
        inputs.files(project.file("src/native/build.sh"), nativeBridgeCoreFiles)
        trackOptionalSlimArchive(archive)
        outputs.files(
            layout.buildDirectory.file("native/$outputTarget/libwasmtime_kmp_bridge.a"),
            layout.buildDirectory.file("native/$outputTarget/libwasmtime.a"),
        )
    }

val buildMacosArm64NativeBridge = registerAppleNativeBridge(
    "buildMacosArm64NativeBridge", "macos-arm64", slimWasmtimeMacosArm64, "macosArm64", buildSlimWasmtimeMacosArm64,
)
val buildIosArm64NativeBridge = registerAppleNativeBridge(
    "buildIosArm64NativeBridge", "ios-arm64", slimWasmtimeIosArm64, "iosArm64", buildSlimWasmtimeIosArm64,
)
val buildIosSimulatorArm64NativeBridge = registerAppleNativeBridge(
    "buildIosSimulatorArm64NativeBridge",
    "ios-simulator-arm64",
    slimWasmtimeIosSimulatorArm64,
    "iosSimulatorArm64",
    buildSlimWasmtimeIosSimulatorArm64,
)

val testLinuxArm64UnderQemu = tasks.register<Exec>("testLinuxArm64UnderQemu") {
    group = "verification"
    description = "Run the Linux ARM64 Kotlin/Native Wasmtime smoke test under Kotlin/Native's bundled QEMU."
    dependsOn("linkDebugTestLinuxArm64")
    workingDir(rootProject.projectDir)
    commandLine(
        "bash",
        project.file("src/native/test-linux-arm64.sh"),
        layout.buildDirectory.file("bin/linuxArm64/debugTest/test.kexe").get().asFile.absolutePath,
    )
    inputs.file(project.file("src/native/test-linux-arm64.sh"))
    inputs.file(layout.buildDirectory.file("bin/linuxArm64/debugTest/test.kexe"))
}

val testNativeSecurity = tasks.register<Exec>("testNativeSecurity") {
    group = "verification"
    description = "Run adversarial native sandbox/cache/lifecycle regression tests."
    dependsOn("buildLinuxNativeBridge")
    workingDir(rootProject.projectDir)
    commandLine(
        "bash",
        project.file("src/native/security/test-security.sh"),
        layout.buildDirectory.dir("native/linuxX64").get().asFile.absolutePath,
    )
    inputs.files(fileTree("src/native/security"))
    inputs.files(nativeBridgeCoreFiles)
}

val buildAndroidArm64NativeBridge = tasks.register<Exec>("buildAndroidArm64NativeBridge") {
    description = "Build the Android ARM64 JNI Wasmtime bridge library."
    if (useFullWasmtime.get() != "1") dependsOn(buildSlimWasmtimeAndroidArm64)
    workingDir(rootProject.projectDir)
    commandLine(wasmtimeBash.get(), project.file("src/native/build.sh"), "android-arm64")
    inputs.files(project.file("src/native/build.sh"), nativeBridgeJniFiles)
    trackOptionalSlimArchive(slimWasmtimeAndroidArm64)
    outputs.file(layout.buildDirectory.file("generated/jniLibs/arm64-v8a/libwasmtime_kmp.so"))
}

val buildAndroidX64NativeBridge = tasks.register<Exec>("buildAndroidX64NativeBridge") {
    description = "Build the Android x86_64 JNI Wasmtime bridge library."
    if (useFullWasmtime.get() != "1") dependsOn(buildSlimWasmtimeAndroidX64)
    workingDir(rootProject.projectDir)
    commandLine(wasmtimeBash.get(), project.file("src/native/build.sh"), "android-x86_64")
    inputs.files(project.file("src/native/build.sh"), nativeBridgeJniFiles)
    trackOptionalSlimArchive(slimWasmtimeAndroidX64)
    outputs.file(layout.buildDirectory.file("generated/jniLibs/x86_64/libwasmtime_kmp.so"))
}

val usePrebuiltAndroidNative = providers.gradleProperty("wasmtimeAndroidPrebuilt")
    .map(String::toBoolean)
    .orElse(false)
val generatedAndroidJniDir = layout.buildDirectory.dir("generated/jniLibs")
val prebuiltAndroidJniDir = layout.projectDirectory.dir(".ci-prebuilt/android-jni")
val androidJniDir = if (usePrebuiltAndroidNative.get()) prebuiltAndroidJniDir.asFile else generatedAndroidJniDir.get().asFile

val buildAndroidNativeBridge = tasks.register("buildAndroidNativeBridge") {
    group = "build"
    description = "Prepare both Android JNI payloads, or validate prebuilt CI payloads."
    if (usePrebuiltAndroidNative.get()) {
        inputs.dir(prebuiltAndroidJniDir)
    } else {
        dependsOn(buildAndroidArm64NativeBridge, buildAndroidX64NativeBridge)
        outputs.dir(generatedAndroidJniDir)
    }
    doLast {
        val arm64 = androidJniDir.resolve("arm64-v8a/libwasmtime_kmp.so")
        val x64 = androidJniDir.resolve("x86_64/libwasmtime_kmp.so")
        check(arm64.isFile && arm64.length() > 0) { "Missing Android ARM64 JNI payload: $arm64" }
        check(x64.isFile && x64.length() > 0) { "Missing Android x86_64 JNI payload: $x64" }
    }
}

extensions.configure<KotlinMultiplatformAndroidComponentsExtension> {
    onVariants { variant ->
        variant.sources.jniLibs?.addStaticSourceDirectory(androidJniDir.absolutePath)
    }
}

tasks.matching { it.name == "mergeAndroidMainJniLibFolders" }.configureEach {
    dependsOn("buildAndroidNativeBridge")
}

val buildJvmLinuxX64NativeBridge = tasks.register<Exec>("buildJvmLinuxX64NativeBridge") {
    description = "Build the JVM Linux x64 JNI Wasmtime bridge library."
    if (useFullWasmtime.get() != "1") dependsOn(buildSlimWasmtimeLinux)
    workingDir(rootProject.projectDir)
    commandLine(wasmtimeBash.get(), project.file("src/native/build.sh"), "jvm-linux-x64")
    inputs.files(project.file("src/native/build.sh"), nativeBridgeJniFiles)
    trackOptionalSlimArchive(slimWasmtimeLinux)
    outputs.file(layout.buildDirectory.file("native/jvmLinuxX64/libwasmtime_kmp.so"))
}

val buildJvmLinuxArm64NativeBridge = tasks.register<Exec>("buildJvmLinuxArm64NativeBridge") {
    description = "Build the JVM Linux ARM64 JNI Wasmtime bridge library."
    if (!usePrebuiltLinuxArm64.get() && useFullWasmtime.get() != "1") dependsOn(buildSlimWasmtimeLinuxArm64)
    onlyIf("JVM Linux ARM64 native payload was not supplied by the ARM64 CI builder") {
        !usePrebuiltLinuxArm64.get()
    }
    workingDir(rootProject.projectDir)
    commandLine(wasmtimeBash.get(), project.file("src/native/build.sh"), "jvm-linux-arm64")
    inputs.files(project.file("src/native/build.sh"), nativeBridgeJniFiles)
    trackOptionalSlimArchive(slimWasmtimeLinuxArm64)
    outputs.file(layout.buildDirectory.file("native/jvmLinuxArm64/libwasmtime_kmp.so"))
}

tasks.register("buildJvmNativeBridge") {
    group = "build"
    description = "Build all JVM Linux native payloads."
    dependsOn(buildJvmLinuxX64NativeBridge, buildJvmLinuxArm64NativeBridge)
}

val jvmLinuxX64NativeJar = tasks.register<Jar>("jvmLinuxX64NativeJar") {
    group = "build"
    description = "Package the Linux x86_64 JNI bridge without JVM classes."
    dependsOn(buildJvmLinuxX64NativeBridge)
    archiveBaseName.set("${project.name}-jvm")
    archiveClassifier.set("linux-x64")
    from(layout.buildDirectory.file("native/jvmLinuxX64/libwasmtime_kmp.so")) {
        into("native/linux-x64")
    }
}

val jvmLinuxArm64NativeJar = tasks.register<Jar>("jvmLinuxArm64NativeJar") {
    group = "build"
    description = "Package the Linux ARM64 JNI bridge without JVM classes."
    dependsOn(buildJvmLinuxArm64NativeBridge)
    archiveBaseName.set("${project.name}-jvm")
    archiveClassifier.set("linux-arm64")
    from(layout.buildDirectory.file("native/jvmLinuxArm64/libwasmtime_kmp.so")) {
        into("native/linux-arm64")
    }
}

val wasmtimeMavenRepository = providers.gradleProperty("wasmtimeMavenRepository")
    .orElse(providers.environmentVariable("WASMTIME_MAVEN_REPOSITORY"))

fun registerJvmClassifierRepositoryCopy(
    taskName: String,
    jarTask: TaskProvider<Jar>,
) = tasks.register(taskName) {
    group = "publishing"
    description = "Copy ${jarTask.name} into the configured Wasmtime Maven repository."
    dependsOn(jarTask)
    doLast {
        val repository = file(wasmtimeMavenRepository.get())
        val destination = repository
            .resolve(project.group.toString().replace('.', '/'))
            .resolve("${project.name}-jvm")
            .resolve(project.version.toString())
        destination.mkdirs()
        val source = jarTask.get().archiveFile.get().asFile
        source.copyTo(destination.resolve(source.name), overwrite = true)
    }
}

registerJvmClassifierRepositoryCopy(
    "copyJvmLinuxX64ClassifierToWasmtimeRepository",
    jvmLinuxX64NativeJar,
)
registerJvmClassifierRepositoryCopy(
    "copyJvmLinuxArm64ClassifierToWasmtimeRepository",
    jvmLinuxArm64NativeJar,
)

val jvmNativeArchAttribute = Attribute.of(
    "dev.brahmkshatriya.wasmtime.jvm.native.arch",
    String::class.java,
)

fun nativeJvmElements(name: String, arch: String, artifactTask: TaskProvider<Jar>) =
    configurations.create(name) {
        isCanBeConsumed = true
        isCanBeResolved = false
        attributes {
            attribute(Category.CATEGORY_ATTRIBUTE, objects.named("wasmtime-jni"))
            attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
            attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
            attribute(jvmNativeArchAttribute, arch)
        }
        outgoing.artifact(artifactTask)
    }

nativeJvmElements("jvmLinuxX64NativeElements", "linux-x64", jvmLinuxX64NativeJar)
nativeJvmElements("jvmLinuxArm64NativeElements", "linux-arm64", jvmLinuxArm64NativeJar)

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }
    android {
        namespace = "dev.brahmkshatriya.wasmtime"
        compileSdk {
            val parts = libs.versions.compileSdk.get().split('.').map(String::toInt)
            version = release(parts[0]) { minorApiLevel = parts[1] }
        }
        minSdk = 24
    }
    jvm()
    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
    wasmJs {
        browser()
        nodejs()
    }
    linuxX64 {
        compilations.getByName("main") {
            cinterops.create("wasmtimeKmp") {
                header(project.file("src/native/wasmtime_kmp.h"))
                defFile(project.file("src/native/wasmtimeKmpLinux.def"))
                packageName("dev.brahmkshatriya.wasmtime.cinterop")
                val nativeDir = layout.buildDirectory.dir("native/linuxX64").get().asFile
                extraOpts(
                    "-libraryPath", nativeDir.absolutePath,
                    "-staticLibrary", "libwasmtime_kmp_bridge.a",
                    "-staticLibrary", "libwasmtime.a",
                )
            }
        }
    }
    linuxArm64 {
        compilations.getByName("main") {
            cinterops.create("wasmtimeKmp") {
                header(project.file("src/native/wasmtime_kmp.h"))
                defFile(project.file("src/native/wasmtimeKmpLinux.def"))
                packageName("dev.brahmkshatriya.wasmtime.cinterop")
                val nativeDir = layout.buildDirectory.dir("native/linuxArm64").get().asFile
                extraOpts(
                    "-libraryPath", nativeDir.absolutePath,
                    "-staticLibrary", "libwasmtime_kmp_bridge.a",
                    "-staticLibrary", "libwasmtime.a",
                )
            }
        }
    }

    mingwX64 {
        compilations.getByName("main") {
            cinterops.create("wasmtimeKmp") {
                header(project.file("src/native/wasmtime_kmp.h"))
                defFile(project.file("src/native/wasmtimeKmpWindows.def"))
                packageName("dev.brahmkshatriya.wasmtime.cinterop")
                val nativeDir = layout.buildDirectory.dir("native/mingwX64").get().asFile
                extraOpts(
                    "-libraryPath", nativeDir.absolutePath,
                    "-staticLibrary", "libwasmtime_kmp_bridge.a",
                    "-staticLibrary", "libwasmtime.a",
                )
            }
        }
    }

    macosArm64 {
        compilations.getByName("main") {
            cinterops.create("wasmtimeKmp") {
                header(project.file("src/native/wasmtime_kmp.h"))
                defFile(project.file("src/native/wasmtimeKmpApple.def"))
                packageName("dev.brahmkshatriya.wasmtime.cinterop")
                val nativeDir = layout.buildDirectory.dir("native/macosArm64").get().asFile
                extraOpts(
                    "-libraryPath", nativeDir.absolutePath,
                    "-staticLibrary", "libwasmtime_kmp_bridge.a",
                    "-staticLibrary", "libwasmtime.a",
                )
            }
        }
    }

    iosArm64 {
        compilations.getByName("main") {
            cinterops.create("wasmtimeKmp") {
                header(project.file("src/native/wasmtime_kmp.h"))
                defFile(project.file("src/native/wasmtimeKmpApple.def"))
                packageName("dev.brahmkshatriya.wasmtime.cinterop")
                val nativeDir = layout.buildDirectory.dir("native/iosArm64").get().asFile
                extraOpts(
                    "-libraryPath", nativeDir.absolutePath,
                    "-staticLibrary", "libwasmtime_kmp_bridge.a",
                    "-staticLibrary", "libwasmtime.a",
                )
            }
        }
    }

    iosSimulatorArm64 {
        compilations.getByName("main") {
            cinterops.create("wasmtimeKmp") {
                header(project.file("src/native/wasmtime_kmp.h"))
                defFile(project.file("src/native/wasmtimeKmpApple.def"))
                packageName("dev.brahmkshatriya.wasmtime.cinterop")
                val nativeDir = layout.buildDirectory.dir("native/iosSimulatorArm64").get().asFile
                extraOpts(
                    "-libraryPath", nativeDir.absolutePath,
                    "-staticLibrary", "libwasmtime_kmp_bridge.a",
                    "-staticLibrary", "libwasmtime.a",
                )
            }
        }
    }


    sourceSets.commonMain.dependencies {
        implementation(libs.kotlin.coroutines.core)
    }

    sourceSets {
        val commonMain = getByName("commonMain")
        listOf(
            "linuxX64Main",
            "linuxArm64Main",
            "mingwX64Main",
            "macosArm64Main",
            "iosArm64Main",
            "iosSimulatorArm64Main",
        ).forEach { sourceSetName ->
            getByName(sourceSetName) {
                dependsOn(commonMain)
                // Cinterop declarations are target-specific. Keep the shared native implementation
                // in each leaf source set so root metadata never commonizes host-specific cinterops.
                kotlin.srcDir("src/nativeLeafMain/kotlin")
            }
        }
        val commonTest = getByName("commonTest")
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        val nativeHostTest = maybeCreate("nativeHostTest").apply {
            dependsOn(commonTest)
        }
        listOf(
            "linuxX64Test",
            "linuxArm64Test",
            "mingwX64Test",
            "macosArm64Test",
            "iosArm64Test",
            "iosSimulatorArm64Test",
        ).forEach { getByName(it).dependsOn(nativeHostTest) }
        nativeHostTest.dependencies {
            implementation(kotlin("test"))
        }
        val jniMain = create("jniMain") {
            dependsOn(commonMain)
        }
        getByName("androidMain") {
            dependsOn(jniMain)
        }
        getByName("jvmMain") {
            dependsOn(jniMain)
        }
        getByName("wasmJsMain") {
            kotlin.srcDir(generateWasmJsScripts)
        }
    }
}

tasks.matching { it.name == "jvmTest" }.configureEach {
    dependsOn(jvmLinuxX64NativeJar)
    if (this is Test) {
        classpath = classpath.plus(files(jvmLinuxX64NativeJar.flatMap { it.archiveFile }))
    }
}

fun org.gradle.api.Task.useEmbeddedNativeArchives(buildTask: Any, target: String) {
    dependsOn(buildTask)
    inputs.files(
        layout.buildDirectory.file("native/$target/libwasmtime_kmp_bridge.a"),
        layout.buildDirectory.file("native/$target/libwasmtime.a"),
    )
}

tasks.matching { it.name == "cinteropWasmtimeKmpLinuxX64" }.configureEach {
    useEmbeddedNativeArchives("buildLinuxNativeBridge", "linuxX64")
}
tasks.matching { it.name == "cinteropWasmtimeKmpLinuxArm64" }.configureEach {
    useEmbeddedNativeArchives("buildLinuxArm64NativeBridge", "linuxArm64")
}
tasks.matching { it.name == "cinteropWasmtimeKmpMingwX64" }.configureEach {
    useEmbeddedNativeArchives(buildWindowsNativeBridge, "mingwX64")
}
if (System.getProperty("os.name").lowercase().contains("mac")) {
    tasks.matching { it.name == "cinteropWasmtimeKmpMacosArm64" }.configureEach {
        useEmbeddedNativeArchives(buildMacosArm64NativeBridge, "macosArm64")
    }
    tasks.matching { it.name == "cinteropWasmtimeKmpIosArm64" }.configureEach {
        useEmbeddedNativeArchives(buildIosArm64NativeBridge, "iosArm64")
    }
    tasks.matching { it.name == "cinteropWasmtimeKmpIosSimulatorArm64" }.configureEach {
        useEmbeddedNativeArchives(buildIosSimulatorArm64NativeBridge, "iosSimulatorArm64")
    }
}

val verifyAppleNativeLink = tasks.register("verifyAppleNativeLink") {
    group = "verification"
    description = "Link macOS ARM64, iOS ARM64, and iOS Simulator ARM64 native smoke tests on a macOS/Xcode host."
    onlyIf { System.getProperty("os.name").lowercase().contains("mac") }
    if (System.getProperty("os.name").lowercase().contains("mac")) {
        dependsOn("linkDebugTestMacosArm64", "linkDebugTestIosArm64", "linkDebugTestIosSimulatorArm64")
    }
}

if (System.getProperty("os.name").lowercase().contains("linux")) {
    tasks.named("check").configure { dependsOn(testNativeSecurity) }
}
