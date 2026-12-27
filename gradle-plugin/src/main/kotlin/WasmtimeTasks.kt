package dev.brahmkshatriya.wasmtime.gradle

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Properties
import java.util.zip.ZipFile
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import org.gradle.process.ExecOperations

private val WASM_HEADER = byteArrayOf(0, 97, 115, 109, 1, 0, 0, 0)
private val STRIPPED_CUSTOM_SECTIONS = setOf("name", "producers", "sourceMappingURL")

private class UlebValue(
    val value: Int,
    val nextOffset: Int,
)

private fun readUleb(bytes: ByteArray, start: Int): UlebValue {
    var cursor = start
    var value = 0
    var shift = 0
    while (true) {
        check(cursor < bytes.size) { "Truncated ULEB128" }
        val byte = bytes[cursor++].toInt() and 0xff
        value = value or ((byte and 0x7f) shl shift)
        if (byte and 0x80 == 0) return UlebValue(value, cursor)
        shift += 7
        check(shift < 32) { "Wasm section is too large" }
    }
}

internal fun stripWasmMetadata(source: File, target: File) {
    val bytes = source.readBytes()
    check(bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(WASM_HEADER)) {
        "Not a WebAssembly v1 binary: $source"
    }
    val output = ByteArrayOutputStream(bytes.size)
    output.write(bytes, 0, 8)
    var cursor = 8
    while (cursor < bytes.size) {
        val sectionStart = cursor
        val sectionId = bytes[cursor++].toInt() and 0xff
        val payload = readUleb(bytes, cursor)
        val payloadEnd = payload.nextOffset + payload.value
        check(payloadEnd <= bytes.size) { "Truncated Wasm section in $source" }
        val customName = if (sectionId == 0) {
            val nameHeader = readUleb(bytes, payload.nextOffset)
            val nameEnd = nameHeader.nextOffset + nameHeader.value
            if (nameEnd <= payloadEnd) bytes.copyOfRange(nameHeader.nextOffset, nameEnd).decodeToString() else null
        } else null
        if (customName !in STRIPPED_CUSTOM_SECTIONS) {
            output.write(bytes, sectionStart, payloadEnd - sectionStart)
        }
        cursor = payloadEnd
    }
    target.parentFile.mkdirs()
    target.writeBytes(output.toByteArray())
}

internal fun runTypePruner(
    pruner: File,
    source: File,
    target: File,
    extraArgs: List<String> = emptyList(),
) {
    target.parentFile.mkdirs()
    val process = ProcessBuilder(listOf(pruner.absolutePath, source.absolutePath, target.absolutePath) + extraArgs)
        .inheritIO()
        .start()
    if (process.waitFor() != 0) {
        throw GradleException("Wasm type pruner failed for $source")
    }
}

/**
 * Builds the bundled Rust helper that removes unreachable Wasm GC type groups.
 *
 * This task is registered automatically by the Wasmtime Gradle plugins; consumers normally invoke
 * `exportWasmtimeExtension` or `buildWasmtimeRuntime` instead of configuring it directly.
 */
@DisableCachingByDefault(because = "Extracts or compiles a host-specific wasm-type-pruner executable")
abstract class BuildWasmTypePrunerTask : DefaultTask() {
    @get:Input
    abstract val rustVersion: Property<String>

    @get:Input
    @get:Optional
    abstract val prebuiltExecutable: Property<String>

    @get:Input
    abstract val prunerRevision: Property<String>

    @get:Internal
    abstract val rootProjectDirectory: DirectoryProperty

    @get:OutputFile
    abstract val outputExecutable: RegularFileProperty

    @TaskAction
    fun build() {
        val output = outputExecutable.get().asFile
        val osNameLower = System.getProperty("os.name").lowercase()
        val osArchLower = System.getProperty("os.arch").lowercase()
        val hostOsTag = when {
            "win" in osNameLower -> "windows"
            "mac" in osNameLower || "darwin" in osNameLower -> "macos"
            else -> "linux"
        }
        val hostArchTag = when (osArchLower) {
            "aarch64", "arm64" -> "aarch64"
            "x86_64", "amd64" -> "x86_64"
            else -> osArchLower
        }
        val suffix = if (hostOsTag == "windows") ".exe" else ""

        val prebuilt = prebuiltExecutable.orNull?.takeIf(String::isNotBlank)?.let(::File)
        if (prebuilt != null && prebuilt.isFile) {
            output.parentFile.mkdirs()
            prebuilt.copyTo(output, overwrite = true)
            output.setExecutable(true)
            return
        }

        val bundledResource = "/wasm-type-pruner/bin/$hostOsTag-$hostArchTag/wasm-type-pruner$suffix"
        val bundledStream = javaClass.getResourceAsStream(bundledResource)
        if (bundledStream != null) {
            output.parentFile.mkdirs()
            bundledStream.use { input ->
                output.outputStream().use(input::copyTo)
            }
            output.setExecutable(true)
            return
        }

        val source = File(temporaryDir, "source").apply {
            deleteRecursively()
            mkdirs()
        }
        fun extract(resource: String, target: File) {
            target.parentFile.mkdirs()
            javaClass.getResourceAsStream(resource)?.use { input ->
                target.outputStream().use(input::copyTo)
            } ?: throw GradleException("Missing Gradle plugin resource: $resource")
        }
        extract("/wasm-type-pruner/Cargo.toml", File(source, "Cargo.toml"))
        extract("/wasm-type-pruner/Cargo.lock", File(source, "Cargo.lock"))
        extract("/wasm-type-pruner/main.rs", File(source, "src/main.rs"))

        val rootDir = rootProjectDirectory.get().asFile
        val privateDeps = File(rootDir, "lib/src/native/.deps")
        val privateCargoHome = File(privateDeps, "cargo")
        val privateRustupHome = File(privateDeps, "rustup")
        val privateCargo = File(privateCargoHome, "bin/cargo")
        val configuredCargo = System.getenv("CARGO")?.takeIf(String::isNotBlank)
        val cargo = configuredCargo ?: privateCargo.takeIf(File::isFile)?.absolutePath ?: "cargo"
        val cargoTarget = File(temporaryDir, "target")

        val builder = ProcessBuilder(
            cargo,
            "build",
            "--release",
            "--locked",
            "--manifest-path",
            File(source, "Cargo.toml").absolutePath,
        ).directory(rootDir).inheritIO()
        builder.environment()["CARGO_TARGET_DIR"] = cargoTarget.absolutePath
        if (configuredCargo == null && privateCargo.isFile) {
            builder.environment()["CARGO_HOME"] = privateCargoHome.absolutePath
            builder.environment()["RUSTUP_HOME"] = privateRustupHome.absolutePath
            builder.environment()["RUSTUP_TOOLCHAIN"] = rustVersion.get()
        }
        val result = builder.start().waitFor()
        if (result != 0) throw GradleException("Failed to build wasm-type-pruner")

        val built = File(cargoTarget, "release/wasm-type-pruner$suffix")
        if (!built.isFile) throw GradleException("wasm-type-pruner output not found: $built")
        output.parentFile.mkdirs()
        built.copyTo(output, overwrite = true)
        output.setExecutable(true)
    }
}

/**
 * Produces the final stripped/pruned extension Wasm file from the compiled `wasmWasi` KLIB.
 *
 * Registered as `exportWasmtimeExtension` by [WasmtimeExtensionPlugin]. Its primary output is [outputWasm].
 */
@DisableCachingByDefault(because = "Runs the external Kotlin/Wasm compiler and native wasm-type-pruner")
abstract class ExportWasmtimeExtensionTask @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val extensionKlib: DirectoryProperty

    @get:Classpath
    abstract val externalLibraries: ConfigurableFileCollection

    @get:Classpath
    abstract val compilerClasspath: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val typePruner: RegularFileProperty

    @get:OutputFile
    abstract val outputWasm: RegularFileProperty

    @get:Input
    abstract val extensionId: Property<String>

    @get:Input
    abstract val extensionName: Property<String>

    @get:Input
    abstract val extensionVersion: Property<String>

    @get:Input
    abstract val apiVersion: Property<Int>

    @get:Input
    abstract val contractInterface: Property<String>

    @get:Input
    abstract val capabilities: ListProperty<String>

    @get:OutputFile
    abstract val outputManifest: RegularFileProperty

    @TaskAction
    fun export() {
        val klib = extensionKlib.get().asFile
        val properties = Properties().apply {
            File(klib, "default/manifest").inputStream().use(::load)
        }
        val uniqueName = properties.getProperty("unique_name")
            ?: throw GradleException("Extension KLIB has no unique_name: $klib")
        val outputName = properties.getProperty("jsOutputName")
            ?: uniqueName.replace(Regex("[^A-Za-z0-9._-]+"), "_")
        val linkedDir = File(temporaryDir, "linked").apply {
            deleteRecursively()
            mkdirs()
        }
        val libraries = externalLibraries.files
            .filter(File::exists)
            .joinToString(File.pathSeparator) { it.absolutePath }
        if (libraries.isBlank()) {
            throw GradleException("Extension compile classpath is empty; compileOnly runtime KLIBs are required")
        }

        execOperations.javaexec {
            classpath(compilerClasspath)
            mainClass.set("org.jetbrains.kotlin.cli.js.KotlinWasmCompiler")
            maxHeapSize = "3g"
            jvmArgs("--enable-native-access=ALL-UNNAMED")
            args(
                "-Xinclude=${klib.absolutePath}",
                "-Xir-produce-js",
                "-main", "call",
                "-Xmulti-platform",
                "-ir-output-dir", linkedDir.absolutePath,
                "-source-map",
                "-source-map-embed-sources", "never",
                "-Xir-module-name=$uniqueName",
                "-Xwasm-target=wasm-wasi",
                "-Xir-dce",
                "-Xwasm-included-module-only",
                "-libraries", libraries,
                "-ir-output-name=$outputName",
            )
        }.assertNormalExitValue()

        val linked = File(linkedDir, "$outputName.wasm")
        if (!linked.isFile) throw GradleException("Kotlin compiler did not emit $linked")
        val stripped = File(temporaryDir, "stripped.wasm")
        stripWasmMetadata(linked, stripped)
        runTypePruner(
            typePruner.get().asFile,
            stripped,
            outputWasm.get().asFile,
            listOf("--import-exception-tag", "--strip-leaf-exports"),
        )

        val manifest = outputManifest.get().asFile
        manifest.parentFile.mkdirs()
        manifest.writeText(
            buildString {
                appendLine("id=${extensionId.get()}")
                appendLine("name=${extensionName.get()}")
                appendLine("version=${extensionVersion.get()}")
                appendLine("apiVersion=${apiVersion.get()}")
                appendLine("contract=${contractInterface.get()}")
                appendLine("capabilities=${capabilities.get().distinct().sorted().joinToString(",")}")
            }
        )
    }
}


/** Assembles the host runtime and resolved extension bundles into generated application resources. */
@DisableCachingByDefault(because = "Assembles host runtime and extension resources")
abstract class AssembleWasmtimeHostResourcesTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val runtimeDirectory: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val extensionBundles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun assemble() {
        val output = outputDirectory.get().asFile.apply {
            deleteRecursively()
            mkdirs()
        }
        val filesRoot = File(output, "files/wasmtime").apply { mkdirs() }
        val runtimeOutput = File(filesRoot, "runtime")
        check(runtimeDirectory.get().asFile.copyRecursively(runtimeOutput, overwrite = true)) {
            "Failed to copy generated Wasmtime runtime resources"
        }

        val extensionsRoot = File(filesRoot, "extensions").apply { mkdirs() }
        val seenIds = linkedSetOf<String>()
        val index = mutableListOf<String>()
        extensionBundles.files.sortedBy(File::getAbsolutePath).forEach { bundle ->
            val manifest = File(bundle, "extension.properties")
            val wasm = File(bundle, "extension.wasm")
            if (!manifest.isFile || !wasm.isFile) {
                throw GradleException(
                    "Invalid Wasmtime extension artifact $bundle; expected extension.properties and extension.wasm"
                )
            }
            val properties = Properties().apply { manifest.inputStream().use(::load) }
            val id = properties.getProperty("id")?.trim().orEmpty()
            if (!id.matches(Regex("[A-Za-z0-9._-]+"))) {
                throw GradleException("Invalid Wasmtime extension id '$id' in $manifest")
            }
            if (!seenIds.add(id)) throw GradleException("Duplicate Wasmtime extension id '$id'")

            val target = File(extensionsRoot, id).apply { mkdirs() }
            wasm.copyTo(File(target, "extension.wasm"), overwrite = true)
            manifest.copyTo(File(target, "extension.properties"), overwrite = true)
            index += listOf(
                id,
                "files/wasmtime/extensions/$id/extension.wasm",
                "files/wasmtime/extensions/$id/extension.properties",
            ).joinToString("\t")
        }
        File(filesRoot, "extensions.tsv").writeText(
            index.joinToString("\n", postfix = if (index.isEmpty()) "" else "\n")
        )
    }
}


/** Generates strongly typed descriptors for extension artifacts resolved by the host. */
@DisableCachingByDefault(because = "Generates Kotlin source descriptors from extension manifests")
abstract class GenerateWasmtimeArtifactsSourceTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val extensionBundles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val descriptors = extensionBundles.files.sortedBy(File::getAbsolutePath).map { bundle ->
            val manifest = File(bundle, "extension.properties")
            if (!manifest.isFile) throw GradleException("Invalid Wasmtime extension artifact $bundle")
            val properties = Properties().apply { manifest.inputStream().use(::load) }
            arrayOf(
                properties.getProperty("id")?.trim().orEmpty(),
                properties.getProperty("name")?.trim().orEmpty(),
                properties.getProperty("version")?.trim().orEmpty(),
                properties.getProperty("contract")?.trim().orEmpty(),
                properties.getProperty("apiVersion")?.trim().orEmpty(),
            )
        }
        val duplicateIds = descriptors.groupBy { it[0] }.filterValues { it.size > 1 }
        if (duplicateIds.isNotEmpty()) throw GradleException("Duplicate Wasmtime extension ids: ${duplicateIds.keys}")

        fun quote(value: String): String = buildString {
            append('"')
            value.forEach { char ->
                when (char) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(char)
                }
            }
            append('"')
        }
        fun identifier(id: String): String {
            val pieces = id.split(Regex("[^A-Za-z0-9]+"))
                .filter(String::isNotBlank)
            val raw = pieces.mapIndexed { index, piece ->
                if (index == 0) piece.replaceFirstChar(Char::lowercaseChar)
                else piece.replaceFirstChar(Char::uppercaseChar)
            }.joinToString("").ifBlank { "extension" }
            return if (raw.firstOrNull()?.isDigit() == true) "extension$raw" else raw
        }

        val entries = descriptors.joinToString(",\n") { fields ->
            val apiVersion = fields[4].toIntOrNull()
                ?: throw GradleException("Invalid apiVersion for extension '${fields[0]}'")
            val id = fields[0]
            """        WasmtimeBundledExtension(
            id = ${quote(id)},
            name = ${quote(fields[1])},
            version = ${quote(fields[2])},
            apiVersion = $apiVersion,
            contract = ${quote(fields[3])},
            wasmResourcePath = ${quote("files/wasmtime/extensions/$id/extension.wasm")},
            manifestResourcePath = ${quote("files/wasmtime/extensions/$id/extension.properties")},
        )"""
        }
        val named = descriptors.joinToString("\n") { fields ->
            "    public val ${identifier(fields[0])}: WasmtimeBundledExtension get() = get(${quote(fields[0])})"
        }

        val output = outputDirectory.file(
            "dev/brahmkshatriya/wasmtime/generated/WasmtimeBundledExtensions.kt"
        ).get().asFile
        output.parentFile.mkdirs()
        output.writeText(
            """
            package dev.brahmkshatriya.wasmtime.generated

            import dev.brahmkshatriya.wasmtime.WasmtimeBundledExtension

            public object WasmtimeBundledExtensions {
                public const val runtimeManifestResourcePath: String = "files/wasmtime/runtime/runtime.tsv"
                public const val extensionIndexResourcePath: String = "files/wasmtime/extensions.tsv"

                public val all: List<WasmtimeBundledExtension> = listOf(
            $entries
                )

                public fun get(id: String): WasmtimeBundledExtension =
                    all.firstOrNull { it.id == id } ?: error("Unknown bundled Wasmtime extension: ${'$'}id")

            $named
            }
            """.trimIndent() + "\n"
        )
    }
}

private data class RuntimeKlib(
    val file: File,
    val uniqueName: String,
    val outputName: String,
    val dependencies: Set<String>,
)

/**
 * Builds the shared open-world Wasm runtime consumed by extension instances.
 *
 * Registered as `buildWasmtimeRuntime` by [WasmtimeHostPlugin]. [outputDirectory] contains the ordered runtime
 * modules and `runtime.tsv`, which can be loaded with `loadWasmtimeRuntime(...)` from the runtime library.
 */
@DisableCachingByDefault(because = "Runs the external Kotlin/Wasm compiler and native wasm-type-pruner")
abstract class BuildWasmtimeRuntimeTask @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:Classpath
    abstract val runtimeKlibs: ConfigurableFileCollection

    @get:Classpath
    abstract val compilerClasspath: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val typePruner: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun buildRuntime() {
        val output = outputDirectory.get().asFile.apply {
            deleteRecursively()
            mkdirs()
        }
        val scratch = File(temporaryDir, "compiled").apply {
            deleteRecursively()
            mkdirs()
        }
        val klibs = runtimeKlibs.files.filter(File::exists)
            .map { file ->
                val properties = readKlibProperties(file)
                val uniqueName = properties.getProperty("unique_name")
                    ?: throw GradleException("KLIB has no unique_name: $file")
                RuntimeKlib(
                    file = file,
                    uniqueName = uniqueName,
                    outputName = properties.getProperty("jsOutputName")
                        ?: uniqueName.replace(Regex("[^A-Za-z0-9._-]+"), "_"),
                    dependencies = properties.getProperty("depends")
                        ?.split(Regex("\\s+"))
                        ?.filter(String::isNotBlank)
                        ?.toSet()
                        .orEmpty(),
                )
            }
        val duplicates = klibs.groupBy(RuntimeKlib::uniqueName).filterValues { it.size > 1 }
        if (duplicates.isNotEmpty()) {
            throw GradleException("Duplicate Wasm runtime KLIB unique names: ${duplicates.keys}")
        }
        val byName = klibs.associateBy(RuntimeKlib::uniqueName)
        val compileOrder = klibs.sortedWith(compareBy({ it.uniqueName != "kotlin" }, { it.uniqueName }))
        val allLibraries = klibs.joinToString(File.pathSeparator) { it.file.absolutePath }
        val compiled = linkedMapOf<String, File>()

        compileOrder.forEach { entry ->
            val moduleDir = File(scratch, entry.outputName).apply { mkdirs() }
            val libraries = klibs
                .asSequence()
                .filterNot { it.file == entry.file }
                .joinToString(File.pathSeparator) { it.file.absolutePath }
            execOperations.javaexec {
                classpath(compilerClasspath)
                mainClass.set("org.jetbrains.kotlin.cli.js.KotlinWasmCompiler")
                maxHeapSize = "3g"
                jvmArgs("--enable-native-access=ALL-UNNAMED")
                args(
                    "-Xinclude=${entry.file.absolutePath}",
                    "-Xir-produce-js",
                    "-main", "call",
                    "-Xmulti-platform",
                    "-ir-output-dir", moduleDir.absolutePath,
                    "-source-map",
                    "-source-map-embed-sources", "never",
                    "-Xir-module-name=${entry.uniqueName}",
                    "-Xwasm-target=wasm-wasi",
                    "-Xir-dce",
                    "-Xwasm-included-module-only",
                    "-libraries", libraries.ifBlank { allLibraries },
                    "-ir-output-name=${entry.outputName}",
                )
            }.assertNormalExitValue()
            val wasm = File(moduleDir, "${entry.outputName}.wasm")
            if (!wasm.isFile) throw GradleException("Kotlin compiler did not emit $wasm")
            compiled[entry.uniqueName] = wasm
        }

        val pruner = typePruner.get().asFile
        val processed = linkedMapOf<String, File>()
        val actualDependencies = linkedMapOf<String, Set<String>>()
        for (entry in compileOrder) {
            val safe = entry.uniqueName.replace(Regex("[^A-Za-z0-9._-]+"), "_")
            val stripped = File(temporaryDir, "stripped-$safe.wasm")
            val pruned = File(temporaryDir, "pruned-$safe.wasm")
            stripWasmMetadata(checkNotNull(compiled[entry.uniqueName]), stripped)
            val tagArg = if (entry.uniqueName == "kotlin") "--export-exception-tag" else "--import-exception-tag"
            runTypePruner(pruner, stripped, pruned, listOf(tagArg))
            processed[entry.uniqueName] = pruned
            actualDependencies[entry.uniqueName] = readImportModules(pruner, pruned)
                .mapNotNull { module ->
                    if (module.startsWith("<") && module.endsWith(">")) {
                        module.substring(1, module.length - 1).takeIf(byName::containsKey)
                    } else null
                }
                .filterNot { it == entry.uniqueName }
                .toSet()
        }
        val ordered = topologicalOrder(klibs, actualDependencies)

        val manifest = mutableListOf<String>()
        var fileIndex = 0
        ordered.forEach { entry ->
            val fileName = formatRuntimeModuleFileName(fileIndex++)
            checkNotNull(processed[entry.uniqueName]).copyTo(File(output, fileName), overwrite = true)
            manifest += "<${entry.uniqueName}>\t$fileName"

            if (entry.uniqueName == "kotlin") {
                val bridgeName = formatRuntimeModuleFileName(fileIndex++)
                val bridge = File(temporaryDir, "host-memory-bridge.wasm")
                javaClass.getResourceAsStream("/wasmtime/host-memory-bridge.wasm")?.use { input ->
                    bridge.outputStream().use(input::copyTo)
                } ?: throw GradleException("Missing host-memory-bridge.wasm Gradle plugin resource")
                val strippedBridge = File(temporaryDir, "stripped-host-memory-bridge.wasm")
                stripWasmMetadata(bridge, strippedBridge)
                runTypePruner(pruner, strippedBridge, File(output, bridgeName))
                manifest += "wasi_snapshot_preview1\t$bridgeName"
                manifest += "ktor_wasi\t$bridgeName"
            }
        }
        File(output, "runtime.tsv").writeText(manifest.joinToString("\n", postfix = "\n"))
    }

    private fun formatRuntimeModuleFileName(index: Int): String =
        "${index.toString().padStart(2, '0')}.wasm"

    private fun topologicalOrder(
        entries: List<RuntimeKlib>,
        dependencies: Map<String, Set<String>>,
    ): List<RuntimeKlib> {
        val remaining = entries.associateBy(RuntimeKlib::uniqueName).toMutableMap()
        val emitted = linkedSetOf<String>()
        val result = mutableListOf<RuntimeKlib>()
        while (remaining.isNotEmpty()) {
            val ready = remaining.values
                .filter { entry -> dependencies[entry.uniqueName].orEmpty().all(emitted::contains) }
                .sortedWith(compareBy({ it.uniqueName != "kotlin" }, { it.uniqueName }))
            if (ready.isEmpty()) {
                val unresolved = remaining.keys.associateWith { name ->
                    dependencies[name].orEmpty().filter { it in remaining.keys }
                }
                throw GradleException("Cyclic/unresolved Wasm runtime imports: $unresolved")
            }
            for (entry in ready) {
                remaining.remove(entry.uniqueName)
                emitted += entry.uniqueName
                result += entry
            }
        }
        return result
    }

    private fun readImportModules(pruner: File, wasm: File): Set<String> {
        val process = ProcessBuilder(pruner.absolutePath, "imports", wasm.absolutePath)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()
        val modules = process.inputStream.bufferedReader().use { reader ->
            reader.readLines().filter(String::isNotBlank).toSet()
        }
        if (process.waitFor() != 0) {
            throw GradleException("Failed to inspect Wasm imports for $wasm")
        }
        return modules
    }

    private fun readKlibProperties(file: File): Properties = Properties().apply {
        if (file.isDirectory) {
            File(file, "default/manifest").inputStream().use(::load)
        } else {
            ZipFile(file).use { zip ->
                val entry = zip.getEntry("default/manifest")
                    ?: throw GradleException("KLIB has no default/manifest: $file")
                zip.getInputStream(entry).use(::load)
            }
        }
    }
}
