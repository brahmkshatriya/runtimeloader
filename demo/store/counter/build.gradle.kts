@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

plugins {
    kotlin("multiplatform")
    kotlin("plugin.compose")
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.compose")
    id("dev.brahmkshatriya.compose")
    id("dev.brahmkshatriya.runtime-loader.module")
    id("dev.brahmkshatriya.demo.extension")
}

demoExtension {
    id = "counter"
    name = "Counter Extension"
    description = "Extension with Compose UI and exact access to host-owned state."
    icon = "counter"
    repoLink = "https://example.org/counter-extension"
    updateUrl = "https://example.org/counter-extension/update.json"

    capabilities {
        mediaData()
        player()
    }
    author("Demo Author") {
        link = "https://example.org/authors/demo"
    }
}

runtimeLoaderModule {
    api.set(projects.demo.client)
    entry {
        contract.set("dev.brahmkshatriya.runtimeloader.demo.Plugin")
        implementation.set("dev.brahmkshatriya.runtimeloader.extensions.counter.CounterExtension")
    }
    hosts.set(
        listOf(
            projects.demo.apps.jvm,
            projects.demo.apps.linux,
            projects.demo.apps.linuxArm64,
            projects.demo.apps.macosArm64,
            projects.demo.apps.ios,
            projects.demo.apps.windows,
            projects.demo.apps.web,
        )
    )
    verifyCompose.set(true)
}

kotlin {
    jvm()
    wasmJs {
        nodejs()
        binaries.executable()
    }
    android {
        namespace = "dev.brahmkshatriya.runtimeloader.extensions.counter"
        compileSdk {
            version = release(37) {
                minorApiLevel = 2
            }
        }
        minSdk = 24
    }
    linuxX64()
    linuxArm64()
    mingwX64()
    macosArm64()
    iosArm64()

    sourceSets {
        commonMain.dependencies {
            implementation(projects.demo.client)
            implementation("dev.brahmkshatriya.compose.foundation:foundation:1.14.0-alpha01")
            implementation("dev.brahmkshatriya.compose.material3:material3:1.14.0-alpha01")
        }
        linuxX64Main.dependencies {
            compileOnly(projects.runtimeLoader)
            implementation("dev.brahmkshatriya.compose.foundation:foundation:1.14.0-alpha01")
            implementation("dev.brahmkshatriya.compose.material3:material3:1.14.0-alpha01")
        }
        linuxArm64Main.dependencies {
            compileOnly(projects.runtimeLoader)
            implementation("dev.brahmkshatriya.compose.foundation:foundation:1.14.0-alpha01")
            implementation("dev.brahmkshatriya.compose.material3:material3:1.14.0-alpha01")
        }
        mingwX64Main.dependencies {
            compileOnly(projects.runtimeLoader)
            implementation("dev.brahmkshatriya.compose.foundation:foundation:1.14.0-alpha01")
            implementation("dev.brahmkshatriya.compose.material3:material3:1.14.0-alpha01")
        }
        macosArm64Main.dependencies {
            compileOnly(projects.runtimeLoader)
            implementation("dev.brahmkshatriya.compose.foundation:foundation:1.14.0-alpha01")
            implementation("dev.brahmkshatriya.compose.material3:material3:1.14.0-alpha01")
        }
        iosArm64Main.dependencies {
            compileOnly(projects.runtimeLoader)
        }
        wasmJsMain.dependencies {
            implementation("org.jetbrains.compose.ui:ui:1.14.0-alpha01")
        }
        androidMain.dependencies {
            implementation("org.jetbrains.compose.ui:ui:1.14.0-alpha01")
        }
    }
}
