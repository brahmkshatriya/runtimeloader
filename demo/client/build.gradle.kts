@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

plugins {
    kotlin("multiplatform")
    kotlin("plugin.compose")
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.compose")
    id("dev.brahmkshatriya.compose")
    id("dev.brahmkshatriya.demo.native-compatibility")
}

kotlin {
    jvm()
    wasmJs {
        browser()
    }
    android {
        namespace = "dev.brahmkshatriya.runtimeloader.demo.client"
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
            api("org.jetbrains.compose.runtime:runtime:1.14.0-alpha01")
            api("dev.brahmkshatriya.compose.foundation:foundation:1.14.0-alpha01")
            api("dev.brahmkshatriya.compose.material3:material3:1.14.0-alpha01")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
        }
        linuxX64Main.dependencies {
            api("dev.brahmkshatriya.compose.runtime:runtime:1.14.0-alpha01")
            api("dev.brahmkshatriya.compose.foundation:foundation:1.14.0-alpha01")
            api("dev.brahmkshatriya.compose.material3:material3:1.14.0-alpha01")
        }
        linuxArm64Main.dependencies {
            api("dev.brahmkshatriya.compose.runtime:runtime:1.14.0-alpha01")
            api("dev.brahmkshatriya.compose.foundation:foundation:1.14.0-alpha01")
            api("dev.brahmkshatriya.compose.material3:material3:1.14.0-alpha01")
        }
        mingwX64Main.dependencies {
            api("dev.brahmkshatriya.compose.runtime:runtime:1.14.0-alpha01")
            api("dev.brahmkshatriya.compose.foundation:foundation:1.14.0-alpha01")
            api("dev.brahmkshatriya.compose.material3:material3:1.14.0-alpha01")
        }
        macosArm64Main.dependencies {
            api("dev.brahmkshatriya.compose.runtime:runtime:1.14.0-alpha01")
            api("dev.brahmkshatriya.compose.foundation:foundation:1.14.0-alpha01")
            api("dev.brahmkshatriya.compose.material3:material3:1.14.0-alpha01")
        }
    }
}
