package dev.brahmkshatriya.wasmtime.gradle

import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault

private const val EXTENSION_REMOTE_RESOURCE_METHOD = -2147483646

private fun isFastBinaryType(type: String): Boolean =
    type == "kotlin.ByteArray" ||
        type == "kotlin.Int" ||
        type == "kotlin.Long" ||
        type == "kotlin.Boolean" ||
        type == "kotlin.Unit"

private fun encodeValueExpression(type: String, expr: String): String = when (type) {
    "kotlin.ByteArray" -> expr
    "kotlin.Int" -> "encodeWasmtimeInt($expr)"
    "kotlin.Long" -> "encodeWasmtimeLong($expr)"
    "kotlin.Boolean" -> "encodeWasmtimeBoolean($expr)"
    else -> "cbor.encodeToByteArray<$type>($expr)"
}

private fun decodeValueExpression(type: String, expr: String): String = when (type) {
    "kotlin.ByteArray" -> expr
    "kotlin.Int" -> "decodeWasmtimeInt($expr)"
    "kotlin.Long" -> "decodeWasmtimeLong($expr)"
    "kotlin.Boolean" -> "decodeWasmtimeBoolean($expr)"
    else -> "cbor.decodeFromByteArray<$type>($expr)"
}

private fun usesCbor(methods: List<ContractMethod>): Boolean =
    methods.any { method ->
        !isFastBinaryType(method.returnType) || method.parameterTypes.any { !isFastBinaryType(it) }
    }

private fun usesReturnType(methods: List<ContractMethod>, type: String): Boolean =
    methods.any { it.returnType == type }

private fun usesParamType(methods: List<ContractMethod>, type: String): Boolean =
    methods.any { type in it.parameterTypes }

private data class ContractMethod(
    val name: String,
    val returnType: String,
    val parameterTypes: List<String>,
    val methodId: Int,
    val isSuspend: Boolean,
    val kind: ContractMemberKind,
)

private enum class ContractMemberKind {
    FUNCTION,
    PROPERTY_GETTER,
    PROPERTY_SETTER,
}

/**
 * Generates the guest-side adapter that binds a configured contract interface to the annotated implementation.
 *
 * Registered automatically by [WasmtimeExtensionPlugin]; extension authors configure
 * [WasmtimeExtensionSettings.contractInterface] and [WasmtimeExtensionSettings.implementationClass] instead.
 */
@DisableCachingByDefault(because = "Invokes isolated KLIB ABI reader in an external JVM process")
abstract class GenerateWasmtimeExtensionAdapterTask @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:Classpath
    abstract val apiKlibs: ConfigurableFileCollection

    @get:Classpath
    abstract val toolClasspath: ConfigurableFileCollection

    @get:Input
    @get:Optional
    abstract val implementationClass: Property<String>

    @get:Input
    @get:Optional
    abstract val contractInterface: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val implementation = implementationClass.orNull?.takeIf(String::isNotBlank) ?: return clearOutput()
        val contract = contractInterface.orNull?.takeIf(String::isNotBlank) ?: return clearOutput()
        val methods = readContractIsolated(contract, apiKlibs.files, toolClasspath, execOperations)
        clearOutput()
        writeGuestAdapter(implementation, contract, methods)
    }

    private fun clearOutput() {
        outputDirectory.get().asFile.apply {
            deleteRecursively()
            mkdirs()
        }
    }

    private fun writeGuestAdapter(
        entryPoint: String,
        contract: String,
        methods: List<ContractMethod>,
    ) {
        val needsCbor = usesCbor(methods)
        val needsFrameDecoder = methods.any {
            it.parameterTypes.isNotEmpty() && !(it.parameterTypes.size == 1 && it.parameterTypes[0] == "kotlin.ByteArray")
        }
        val branches = methods.joinToString("\n") { method ->
            val singleRawBytes = method.parameterTypes.size == 1 && method.parameterTypes[0] == "kotlin.ByteArray"
            val arguments = if (singleRawBytes) {
                "argumentBytes"
            } else {
                method.parameterTypes.mapIndexed { index, type ->
                    decodeValueExpression(type, "arguments[$index]")
                }.joinToString(", ")
            }
            val callExpression = when (method.kind) {
                ContractMemberKind.FUNCTION -> "implementation.${method.name}($arguments)"
                ContractMemberKind.PROPERTY_GETTER -> "implementation.${method.name}"
                ContractMemberKind.PROPERTY_SETTER -> {
                    require(method.parameterTypes.size == 1) { "property setter must have one parameter" }
                    "implementation.${method.name} = $arguments"
                }
            }
            val decodeArguments = when {
                method.parameterTypes.isEmpty() ->
                    "require(argumentBytes.isEmpty()) { \"method ${method.name} does not accept arguments\" }"
                singleRawBytes -> ""
                else -> "val arguments = decodeWasmtimeArguments(argumentBytes, ${method.parameterTypes.size})"
            }
            val decodeLine = if (decodeArguments.isEmpty()) "" else "\n                    $decodeArguments"
            if (method.returnType == "kotlin.Unit") {
                """                ${method.methodId} -> {$decodeLine
                    $callExpression
                    ByteArray(0)
                }"""
            } else {
                val encodedResult = encodeValueExpression(method.returnType, callExpression)
                """                ${method.methodId} -> {$decodeLine
                    $encodedResult
                }"""
            }
        }
        val cborHeader = if (needsCbor) {
            "@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)\n\n"
        } else {
            ""
        }
        val cborImports = if (needsCbor) {
            """
            import kotlinx.serialization.decodeFromByteArray
            import kotlinx.serialization.encodeToByteArray
            import kotlinx.serialization.cbor.Cbor
            """.trimIndent() + "\n"
        } else {
            ""
        }
        val cborField = if (needsCbor) {
            "private val cbor = Cbor { ignoreUnknownKeys = true }\n"
        } else {
            ""
        }
        val frameDecoder = if (needsFrameDecoder) {
            """
            private fun decodeWasmtimeArguments(bytes: ByteArray, expectedCount: Int): List<ByteArray> {
                require(bytes.size >= 4) { "truncated Wasmtime argument frame" }
                var offset = 0
                fun readInt(): Int {
                    require(offset + 4 <= bytes.size) { "truncated Wasmtime argument frame" }
                    return ((bytes[offset].toInt() and 0xff) or
                        ((bytes[offset + 1].toInt() and 0xff) shl 8) or
                        ((bytes[offset + 2].toInt() and 0xff) shl 16) or
                        ((bytes[offset + 3].toInt() and 0xff) shl 24)).also { offset += 4 }
                }
                val count = readInt()
                require(count == expectedCount) {
                    "Wasmtime argument count mismatch: expected ${'$'}expectedCount, got ${'$'}count"
                }
                val result = ArrayList<ByteArray>(count)
                repeat(count) {
                    val length = readInt()
                    require(length >= 0 && offset + length <= bytes.size) {
                        "invalid Wasmtime argument length: ${'$'}length"
                    }
                    result += bytes.copyOfRange(offset, offset + length)
                    offset += length
                }
                require(offset == bytes.size) { "trailing bytes in Wasmtime argument frame" }
                return result
            }
            """.trimIndent() + "\n\n"
        } else {
            ""
        }
        val scalarHelpers = buildScalarHelpers(
            encodeInt = usesReturnType(methods, "kotlin.Int"),
            decodeInt = usesParamType(methods, "kotlin.Int"),
            encodeLong = usesReturnType(methods, "kotlin.Long"),
            decodeLong = usesParamType(methods, "kotlin.Long"),
            encodeBoolean = usesReturnType(methods, "kotlin.Boolean"),
            decodeBoolean = usesParamType(methods, "kotlin.Boolean"),
        )
        val output = outputDirectory.file(
            "dev/brahmkshatriya/wasmtime/generated/WasmtimeGeneratedExtensionAdapter.kt"
        ).get().asFile
        output.parentFile.mkdirs()
        output.writeText(
            cborHeader + """
            package dev.brahmkshatriya.wasmtime.generated

            import dev.brahmkshatriya.wasmtime.extension.WasmtimeExtensionCall
            import dev.brahmkshatriya.wasmtime.extension.WasmtimeExtensionExecution
            import dev.brahmkshatriya.wasmtime.extension.WasmtimeExtensionLifecycle
            import dev.brahmkshatriya.wasmtime.extension.ExtensionRemoteResources
            import dev.brahmkshatriya.wasmtime.extension.registerWasmtimeExtensionCall
            import kotlinx.coroutines.CancellationException
            """.trimIndent() + "\n" + cborImports + """

            private val implementation: $contract = $entryPoint
            """.trimIndent() + "\n" + cborField + """
            private val call = WasmtimeExtensionCall { methodId, argumentBytes ->
                try {
                    val result = when (methodId) {
                    -2147483648 -> {
                        (implementation as? WasmtimeExtensionLifecycle)?.onLoad()
                        ByteArray(0)
                    }
                    -2147483647 -> {
                        try {
                            (implementation as? WasmtimeExtensionLifecycle)?.onUnload()
                        } finally {
                            ExtensionRemoteResources.clear()
                        }
                        ByteArray(0)
                    }
                    $EXTENSION_REMOTE_RESOURCE_METHOD -> ExtensionRemoteResources.dispatch(argumentBytes)
            $branches
                    else -> error("unknown extension method id: ${'$'}methodId")
                    }
                    WasmtimeExtensionExecution.success(result)
                } catch (cause: CancellationException) {
                    WasmtimeExtensionExecution.cancelled(
                        type = cause::class.simpleName ?: "CancellationException",
                        message = cause.message ?: "extension call cancelled",
                    )
                } catch (cause: Throwable) {
                    WasmtimeExtensionExecution.failure(
                        type = cause::class.simpleName ?: "Throwable",
                        message = cause.message ?: "extension call failed",
                    )
                }
            }

            """.trimIndent() + "\n\n" + frameDecoder + scalarHelpers + """
            fun main() {
                registerWasmtimeExtensionCall(call)
            }
            """.trimIndent() + "\n"
        )
    }

}

/**
 * Generates the host-side `<Contract>WasmtimeProxy` implementation for a compiled contract KLIB.
 *
 * Registered automatically by [WasmtimeHostPlugin]; consumers normally configure
 * [WasmtimeHostSettings.contractInterface] rather than this task directly.
 */
@DisableCachingByDefault(because = "Invokes isolated KLIB ABI reader in an external JVM process")
abstract class GenerateWasmtimeHostProxyTask @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:Classpath
    abstract val apiKlibs: ConfigurableFileCollection

    @get:Classpath
    abstract val toolClasspath: ConfigurableFileCollection

    @get:Input
    @get:Optional
    abstract val contractInterface: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val contract = contractInterface.orNull ?: return clearOutput()
        val methods = readContractIsolated(contract, apiKlibs.files, toolClasspath, execOperations)
        clearOutput()
        writeHostProxy(contract, methods)
    }

    private fun clearOutput() {
        outputDirectory.get().asFile.deleteRecursively()
    }

    private fun writeHostProxy(contract: String, methods: List<ContractMethod>) {
        val simpleName = contract.substringAfterLast('.')
        val className = "${simpleName}WasmtimeProxy"
        val needsCbor = usesCbor(methods)
        val needsFrameEncoder = methods.any {
            it.parameterTypes.isNotEmpty() && !(it.parameterTypes.size == 1 && it.parameterTypes[0] == "kotlin.ByteArray")
        }
        val functionOverrides = methods
            .filter { it.kind == ContractMemberKind.FUNCTION }
            .joinToString("\n\n") { method ->
                val parameters = method.parameterTypes.mapIndexed { index, type -> "p$index: $type" }.joinToString(", ")
                val singleRawBytes = method.parameterTypes.size == 1 && method.parameterTypes[0] == "kotlin.ByteArray"
                val payload = when {
                    method.parameterTypes.isEmpty() -> "ByteArray(0)"
                    singleRawBytes -> "p0"
                    else -> {
                        val elements = method.parameterTypes.mapIndexed { index, type ->
                            encodeValueExpression(type, "p$index")
                        }.joinToString(",\n            ")
                        """encodeWasmtimeArguments(
            $elements
        )"""
                    }
                }
                val suspendModifier = if (method.isSuspend) "suspend " else ""
                val invoke = if (method.isSuspend) "transport.invoke" else "transport.invokeSync"
                if (method.returnType == "kotlin.Unit") {
                    """    override ${suspendModifier}fun ${method.name}($parameters): kotlin.Unit {
        val arguments = $payload
        $invoke(${method.methodId}, arguments)
    }"""
                } else {
                    val decoded = decodeValueExpression(method.returnType, "bytes")
                    """    override ${suspendModifier}fun ${method.name}($parameters): ${method.returnType} {
        val arguments = $payload
        val bytes = $invoke(${method.methodId}, arguments)
        return $decoded
    }"""
                }
            }
        val propertyOverrides = methods
            .filter { it.kind != ContractMemberKind.FUNCTION }
            .groupBy(ContractMethod::name)
            .values
            .joinToString("\n\n") { members ->
                val getter = members.singleOrNull { it.kind == ContractMemberKind.PROPERTY_GETTER }
                    ?: throw GradleException("Wasmtime contract property is missing a getter: ${members.first().name}")
                val setter = members.singleOrNull { it.kind == ContractMemberKind.PROPERTY_SETTER }
                val type = getter.returnType
                val getterDecode = decodeValueExpression(type, "bytes")
                if (setter == null) {
                    """    override val ${getter.name}: $type
        get() {
            val bytes = transport.invokeSync(${getter.methodId}, ByteArray(0))
            return $getterDecode
        }"""
                } else {
                    require(setter.parameterTypes.singleOrNull() == type) {
                        "Wasmtime property setter type mismatch for ${getter.name}"
                    }
                    val setterArg = if (type == "kotlin.ByteArray") {
                        "value"
                    } else {
                        "encodeWasmtimeArguments(${encodeValueExpression(type, "value")})"
                    }
                    """    override var ${getter.name}: $type
        get() {
            val bytes = transport.invokeSync(${getter.methodId}, ByteArray(0))
            return $getterDecode
        }
        set(value) {
            val arguments = $setterArg
            transport.invokeSync(${setter.methodId}, arguments)
        }"""
                }
            }
        val overrides = listOf(functionOverrides, propertyOverrides)
            .filter(String::isNotBlank)
            .joinToString("\n\n")
        val cborHeader = if (needsCbor) {
            "@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)\n\n"
        } else {
            ""
        }
        val cborImports = if (needsCbor) {
            """
            import kotlinx.serialization.decodeFromByteArray
            import kotlinx.serialization.encodeToByteArray
            import kotlinx.serialization.cbor.Cbor
            """.trimIndent() + "\n"
        } else {
            ""
        }
        val cborField = if (needsCbor) {
            "    private val cbor: Cbor = Cbor { ignoreUnknownKeys = true }\n\n"
        } else {
            ""
        }
        val frameEncoder = if (needsFrameEncoder) {
            """

            private fun encodeWasmtimeArguments(vararg arguments: ByteArray): ByteArray {
                val size = 4 + arguments.sumOf { 4 + it.size }
                return ByteArray(size).also { output ->
                    var offset = 0
                    fun writeInt(value: Int) {
                        output[offset++] = value.toByte()
                        output[offset++] = (value ushr 8).toByte()
                        output[offset++] = (value ushr 16).toByte()
                        output[offset++] = (value ushr 24).toByte()
                    }
                    writeInt(arguments.size)
                    arguments.forEach { argument ->
                        writeInt(argument.size)
                        argument.copyInto(output, offset)
                        offset += argument.size
                    }
                }
            }
            """.trimIndent() + "\n"
        } else {
            ""
        }
        val scalarHelpers = buildScalarHelpers(
            encodeInt = usesParamType(methods, "kotlin.Int"),
            decodeInt = usesReturnType(methods, "kotlin.Int"),
            encodeLong = usesParamType(methods, "kotlin.Long"),
            decodeLong = usesReturnType(methods, "kotlin.Long"),
            encodeBoolean = usesParamType(methods, "kotlin.Boolean"),
            decodeBoolean = usesReturnType(methods, "kotlin.Boolean"),
        )
        val output = outputDirectory.file(
            "dev/brahmkshatriya/wasmtime/generated/$className.kt"
        ).get().asFile
        output.parentFile.mkdirs()
        output.writeText(
            cborHeader + """
            package dev.brahmkshatriya.wasmtime.generated

            import dev.brahmkshatriya.wasmtime.WasmtimeExtensionTransport
            """.trimIndent() + "\n" + cborImports + """

            @Suppress("PARAMETER_NAME_CHANGED_ON_OVERRIDE")
            public class $className(
                private val transport: WasmtimeExtensionTransport,
            ) : $contract {
            """.trimIndent() + "\n" + cborField + overrides + "\n\n" + """
                public companion object {
                    public const val CONTRACT: String = "$contract"
                }
            }
            """.trimIndent() + "\n" + frameEncoder + scalarHelpers
        )
    }

}

private fun buildScalarHelpers(
    encodeInt: Boolean,
    decodeInt: Boolean,
    encodeLong: Boolean,
    decodeLong: Boolean,
    encodeBoolean: Boolean,
    decodeBoolean: Boolean,
): String = buildString {
    if (encodeInt) {
        append(
            """
            private fun encodeWasmtimeInt(value: Int): ByteArray = byteArrayOf(
                value.toByte(),
                (value ushr 8).toByte(),
                (value ushr 16).toByte(),
                (value ushr 24).toByte(),
            )

            """.trimIndent(),
        )
    }
    if (decodeInt) {
        append(
            """
            private fun decodeWasmtimeInt(bytes: ByteArray): Int {
                require(bytes.size == 4) { "invalid Wasmtime Int payload size: ${'$'}{bytes.size}" }
                return (bytes[0].toInt() and 0xff) or
                    ((bytes[1].toInt() and 0xff) shl 8) or
                    ((bytes[2].toInt() and 0xff) shl 16) or
                    ((bytes[3].toInt() and 0xff) shl 24)
            }

            """.trimIndent(),
        )
    }
    if (encodeLong) {
        append(
            """
            private fun encodeWasmtimeLong(value: Long): ByteArray = byteArrayOf(
                value.toByte(),
                (value ushr 8).toByte(),
                (value ushr 16).toByte(),
                (value ushr 24).toByte(),
                (value ushr 32).toByte(),
                (value ushr 40).toByte(),
                (value ushr 48).toByte(),
                (value ushr 56).toByte(),
            )

            """.trimIndent(),
        )
    }
    if (decodeLong) {
        append(
            """
            private fun decodeWasmtimeLong(bytes: ByteArray): Long {
                require(bytes.size == 8) { "invalid Wasmtime Long payload size: ${'$'}{bytes.size}" }
                return (bytes[0].toLong() and 0xffL) or
                    ((bytes[1].toLong() and 0xffL) shl 8) or
                    ((bytes[2].toLong() and 0xffL) shl 16) or
                    ((bytes[3].toLong() and 0xffL) shl 24) or
                    ((bytes[4].toLong() and 0xffL) shl 32) or
                    ((bytes[5].toLong() and 0xffL) shl 40) or
                    ((bytes[6].toLong() and 0xffL) shl 48) or
                    ((bytes[7].toLong() and 0xffL) shl 56)
            }

            """.trimIndent(),
        )
    }
    if (encodeBoolean) {
        append(
            """
            private fun encodeWasmtimeBoolean(value: Boolean): ByteArray =
                byteArrayOf(if (value) 1 else 0)

            """.trimIndent(),
        )
    }
    if (decodeBoolean) {
        append(
            """
            private fun decodeWasmtimeBoolean(bytes: ByteArray): Boolean {
                require(bytes.size == 1) { "invalid Wasmtime Boolean payload size: ${'$'}{bytes.size}" }
                return bytes[0] != 0.toByte()
            }

            """.trimIndent(),
        )
    }
}

private fun readContractIsolated(
    contractFqName: String,
    files: Set<File>,
    toolClasspath: ConfigurableFileCollection,
    execOperations: ExecOperations,
): List<ContractMethod> {
    val stdout = ByteArrayOutputStream()
    val self = File(
        WasmtimeContractAbiToolMain::class.java.protectionDomain.codeSource.location.toURI()
    )
    execOperations.javaexec {
        classpath(toolClasspath)
        classpath(self)
        mainClass.set(WasmtimeContractAbiToolMain::class.java.name)
        args(contractFqName)
        args(files.map(File::getAbsolutePath))
        standardOutput = stdout
        errorOutput = System.err
    }.assertNormalExitValue()
    return stdout.toString(Charsets.UTF_8.name())
        .lineSequence()
        .filter(String::isNotBlank)
        .map { line ->
            val parts = line.split('\t')
            if (parts.size < 5) throw GradleException("Invalid Wasmtime contract ABI tool output: $line")
            ContractMethod(
                name = parts[3],
                returnType = parts[4],
                parameterTypes = parts.drop(5),
                methodId = parts[0].toInt(),
                isSuspend = parts[1].toBooleanStrict(),
                kind = ContractMemberKind.valueOf(parts[2]),
            )
        }
        .toList()
}
