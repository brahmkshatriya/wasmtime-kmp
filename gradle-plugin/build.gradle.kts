import org.gradle.api.publish.maven.MavenPublication
import org.gradle.language.jvm.tasks.ProcessResources
import java.io.File

plugins {
    `kotlin-dsl`
    `java-gradle-plugin`
    `maven-publish`
}

group = "dev.brahmkshatriya.wasmtime"
version = providers.gradleProperty("VERSION")
    .orElse(providers.environmentVariable("WASMTIME_KMP_VERSION"))
    .orElse("unspecified")
    .get()

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-gradle-plugin:2.5.0")
    compileOnly("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.5.0")
}

java {
    withSourcesJar()
    withJavadocJar()
}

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
val exeSuffix = if (hostOsTag == "windows") ".exe" else ""
val bundledPrunerOutputDir = layout.buildDirectory.dir("generated/wasm-type-pruner-bin")

val buildBundledWasmTypePruner = tasks.register("buildBundledWasmTypePruner") {
    group = "build"
    description = "Builds and stages the host wasm-type-pruner executable into plugin resources."
    val cargoToml = layout.projectDirectory.file("src/main/resources/wasm-type-pruner/Cargo.toml")
    val cargoLock = layout.projectDirectory.file("src/main/resources/wasm-type-pruner/Cargo.lock")
    val mainRs = layout.projectDirectory.file("src/main/resources/wasm-type-pruner/main.rs")
    val prunerTempDir = layout.buildDirectory.dir("tmp/wasm-type-pruner-build")
    val repoRootDir = layout.projectDirectory.dir("..").asFile
    val osArch = "$hostOsTag-$hostArchTag"
    val suffix = exeSuffix
    val outDirProvider = bundledPrunerOutputDir

    inputs.file(cargoToml)
    inputs.file(cargoLock)
    inputs.file(mainRs)
    outputs.dir(outDirProvider)

    doLast {
        val buildSrcDir = prunerTempDir.get().file("source").asFile.apply {
            deleteRecursively()
            mkdirs()
        }
        cargoToml.asFile.copyTo(File(buildSrcDir, "Cargo.toml"), overwrite = true)
        cargoLock.asFile.copyTo(File(buildSrcDir, "Cargo.lock"), overwrite = true)
        File(buildSrcDir, "src").mkdirs()
        mainRs.asFile.copyTo(File(buildSrcDir, "src/main.rs"), overwrite = true)

        val privateDeps = File(repoRootDir, "lib/src/native/.deps")
        val privateCargoHome = File(privateDeps, "cargo")
        val privateRustupHome = File(privateDeps, "rustup")
        val privateCargo = File(privateCargoHome, "bin/cargo")
        val configuredCargo = System.getenv("CARGO")?.takeIf(String::isNotBlank)
        val cargo = configuredCargo ?: privateCargo.takeIf(File::isFile)?.absolutePath ?: "cargo"
        val cargoTarget = prunerTempDir.get().file("target").asFile

        val pb = ProcessBuilder(
            cargo,
            "build",
            "--release",
            "--locked",
            "--manifest-path",
            File(buildSrcDir, "Cargo.toml").absolutePath,
        ).directory(repoRootDir).inheritIO()
        pb.environment()["CARGO_TARGET_DIR"] = cargoTarget.absolutePath
        if (configuredCargo == null && privateCargo.isFile) {
            pb.environment()["CARGO_HOME"] = privateCargoHome.absolutePath
            pb.environment()["RUSTUP_HOME"] = privateRustupHome.absolutePath
            pb.environment()["RUSTUP_TOOLCHAIN"] = System.getenv("WASMTIME_RUST_VERSION") ?: "1.97.0"
        }
        val exitCode = pb.start().waitFor()
        if (exitCode != 0) {
            throw GradleException("Failed to build bundled wasm-type-pruner (exit $exitCode)")
        }

        val built = File(cargoTarget, "release/wasm-type-pruner$suffix")
        if (!built.isFile) {
            throw GradleException("Bundled wasm-type-pruner output not found: $built")
        }
        val dest = File(outDirProvider.get().asFile, "wasm-type-pruner/bin/$osArch/wasm-type-pruner$suffix")
        dest.parentFile.mkdirs()
        built.copyTo(dest, overwrite = true)
        dest.setExecutable(true)
    }
}

tasks.named<ProcessResources>("processResources") {
    from(buildBundledWasmTypePruner)
}

gradlePlugin {
    plugins {
        create("wasmtimeHost") {
            id = "dev.brahmkshatriya.wasmtime.host"
            implementationClass = "dev.brahmkshatriya.wasmtime.gradle.WasmtimeHostPlugin"
            displayName = "Wasmtime KMP Host Runtime"
            description = "Builds an open-world Kotlin/Wasm runtime bundle for Wasmtime extensions."
        }
        create("wasmtimeExtension") {
            id = "dev.brahmkshatriya.wasmtime.extension"
            implementationClass = "dev.brahmkshatriya.wasmtime.gradle.WasmtimeExtensionPlugin"
            displayName = "Wasmtime KMP Extension"
            description = "Exports tiny open-world Kotlin/Wasm extensions with metadata and GC type pruning."
        }
    }
}

val wasmtimeMavenRepository = providers.gradleProperty("wasmtimeMavenRepository")
    .orElse(providers.environmentVariable("WASMTIME_MAVEN_REPOSITORY"))
val wasmtimeScmUrl = providers.gradleProperty("wasmtimeScmUrl")
    .orElse("https://github.com/brahmkshatriya/wasmtime-kmp")

publishing {
    if (wasmtimeMavenRepository.isPresent) {
        repositories.maven {
            name = "Wasmtime"
            url = uri(wasmtimeMavenRepository.get())
        }
    }
    publications.withType<MavenPublication>().configureEach {
        pom {
            name.set("Wasmtime KMP Gradle Plugin")
            description.set("Gradle plugins for Wasmtime KMP host runtimes and Wasm/WASI extensions.")
            url.set(wasmtimeScmUrl)
            licenses {
                license {
                    name.set("The Apache License, Version 2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                    distribution.set("repo")
                }
            }
            developers {
                developer {
                    id.set("brahmkshatriya")
                    name.set("Shivam Brahmkshatriya")
                    url.set("https://github.com/brahmkshatriya")
                }
            }
            scm {
                val scmUrl = wasmtimeScmUrl.get()
                val scmGitUrl = if (scmUrl.endsWith(".git")) scmUrl else "$scmUrl.git"
                url.set(scmGitUrl)
                connection.set("scm:git:$scmGitUrl")
                developerConnection.set("scm:git:$scmGitUrl")
            }
        }
    }
}

tasks.jar {
    manifest.attributes["Implementation-Version"] = project.version
}
