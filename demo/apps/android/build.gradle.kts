plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

android {
    namespace = "dev.brahmkshatriya.wasmtime.demo"
    compileSdk {
        val parts = libs.versions.compileSdk.get().split('.').map(String::toInt)
        version = release(parts[0]) { minorApiLevel = parts[1] }
    }

    defaultConfig {
        applicationId = "dev.brahmkshatriya.wasmtime.demo"
        minSdk = 24
        targetSdk = compileSdk
        versionCode = 1
        versionName = "1.0"
    }

    sourceSets.getByName("main").jniLibs.directories.add(
        project(":lib").layout.buildDirectory.dir("generated/jniLibs").get().asFile.absolutePath
    )
}

dependencies {
    implementation(projects.demo.client)
    implementation(libs.androidx.activity.compose)
    implementation(libs.bundles.compose.android)
}

tasks.named("preBuild").configure {
    dependsOn(":lib:buildAndroidNativeBridge")
}
