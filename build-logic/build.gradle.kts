import java.util.Properties

plugins {
    `kotlin-dsl`
    `java-gradle-plugin`
    `maven-publish`
    id("com.vanniktech.maven.publish") version "0.37.0"
}

val releaseProperties = Properties().apply {
    rootProject.projectDir.resolve("../gradle/runtime-loader-release.properties")
        .inputStream().use(::load)
}
fun releaseProperty(name: String): String = checkNotNull(releaseProperties.getProperty(name)) {
    "Missing release property '$name'"
}

val projectUrl = releaseProperty("projectUrl")
val projectName = releaseProperty("projectName")
val projectDescription = releaseProperty("projectDescription")
val licenseName = releaseProperty("licenseName")
val licenseUrl = releaseProperty("licenseUrl")
val developerId = releaseProperty("developerId")
val developerName = releaseProperty("developerName")
val developerUrl = releaseProperty("developerUrl")

group = releaseProperty("group")
version = releaseProperty("version")
description = projectDescription

kotlin {
    jvmToolchain(21)
}

val testPluginRuntime = configurations.create("testPluginRuntime")

dependencies {
    // Runtime Loader intentionally supports one KGP/Kotlin/Native toolchain in the 0.2.x line.
    // Do not publish KGP as a transitive plugin dependency: consumers own their Kotlin plugin.
    compileOnly("org.jetbrains.kotlin:kotlin-gradle-plugin:2.5.0")
    implementation("org.ow2.asm:asm:9.9")
    implementation("org.ow2.asm:asm-tree:9.9")
    implementation(localGroovy())
    testPluginRuntime("org.jetbrains.kotlin:kotlin-gradle-plugin:2.5.0")
    testImplementation(gradleTestKit())
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.pluginUnderTestMetadata {
    pluginClasspath.from(testPluginRuntime)
}

tasks.test {
    useJUnitPlatform()
}

gradlePlugin {
    website.set(projectUrl)
    vcsUrl.set("$projectUrl.git")

    plugins {
        create("runtimeLoaderHost") {
            id = "dev.brahmkshatriya.runtime-loader.host"
            implementationClass = "dev.brahmkshatriya.runtimeloader.gradle.RuntimeLoaderHostPlugin"
            displayName = "Kotlin Runtime Loader Host"
            description = "Build and verify host applications that attach separately compiled Runtime Loader modules."
        }
        create("runtimeLoaderModule") {
            id = "dev.brahmkshatriya.runtime-loader.module"
            implementationClass = "dev.brahmkshatriya.runtimeloader.gradle.RuntimeLoaderModulePlugin"
            displayName = "Kotlin Runtime Loader Module"
            description = "Generate and package consumer-owned runtime-loadable Kotlin module entry bridges."
        }
    }
}

mavenPublishing {
    coordinates(group.toString(), "runtime-loader-gradle-plugin", version.toString())
    pom {
        name.set(projectName)
        description.set(projectDescription)
        url.set(projectUrl)
        licenses {
            license {
                name.set(licenseName)
                url.set(licenseUrl)
                distribution.set("repo")
            }
        }
        developers {
            developer {
                id.set(developerId)
                name.set(developerName)
                url.set(developerUrl)
            }
        }
        scm {
            url.set(projectUrl)
            connection.set("scm:git:$projectUrl.git")
            developerConnection.set("scm:git:ssh://git@github.com/brahmkshatriya/runtimeloader.git")
        }
    }
}

publishing {
    repositories {
        maven {
            name = "releaseTest"
            url = uri(rootProject.projectDir.parentFile.resolve("build/release-test-repository"))
        }
    }
}
