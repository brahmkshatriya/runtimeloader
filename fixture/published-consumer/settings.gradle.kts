pluginManagement {
    repositories {
        maven { url = uri(file("../../build/release-test-repository")) }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    plugins {
        kotlin("multiplatform") version "2.5.0"
        id("dev.brahmkshatriya.runtime-loader.host") version "0.2.1"
        id("dev.brahmkshatriya.runtime-loader.module") version "0.2.1"
    }
}

dependencyResolutionManagement {
    repositories {
        maven { url = uri(file("../../build/release-test-repository")) }
        google()
        mavenCentral()
    }
}

rootProject.name = "runtime-loader-published-consumer"
include(":api", ":module", ":host")
