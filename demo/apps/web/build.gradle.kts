@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

plugins {
    kotlin("multiplatform")
    kotlin("plugin.compose")
    id("org.jetbrains.compose")
    id("dev.brahmkshatriya.runtime-loader.host")
}

runtimeLoaderHost {
    wasmModuleRunner.set("runRuntimeLoadedModule")
}

kotlin {
    wasmJs {
        browser()
        nodejs()
        binaries.executable()
    }

    sourceSets.wasmJsMain.dependencies {
        implementation(projects.demo.client)
        implementation(projects.runtimeLoader)
        implementation("org.jetbrains.compose.ui:ui:1.14.0-alpha01")
        implementation("dev.brahmkshatriya.compose.material3:material3:1.14.0-alpha01")
    }
}
