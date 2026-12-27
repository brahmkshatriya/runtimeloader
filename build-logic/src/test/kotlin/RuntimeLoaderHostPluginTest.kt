package dev.brahmkshatriya.runtimeloader.gradle

import org.gradle.testkit.runner.GradleRunner
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.Test

class RuntimeLoaderHostPluginTest {
    @Test
    fun `open-world host registers resource staging, sdk export, run tasks, and compose-native linker defaults`() {
        val projectDir = createTempDirectory("runtime-loader-open-world-dsl-test").toFile()
        projectDir.deleteOnExit()
        val sdkExportRoot = File(projectDir, "exported-sdk")

        projectDir.resolve("settings.gradle.kts").writeText(
            """
            pluginManagement {
                repositories {
                    mavenCentral()
                    gradlePluginPortal()
                }
            }
            dependencyResolutionManagement {
                repositories { mavenCentral() }
            }
            rootProject.name = "open-world-dsl-test"
            include(":openWorldApp", ":noResourcesApp")
            """.trimIndent()
        )

        projectDir.resolve("openWorldApp").mkdirs()
        projectDir.resolve("openWorldApp/build.gradle.kts").writeText(
            """
            import java.io.File
            import org.gradle.api.file.ConfigurableFileCollection
            import org.gradle.api.model.ObjectFactory
            import javax.inject.Inject

            plugins {
                kotlin("multiplatform")
                id("dev.brahmkshatriya.runtime-loader.host")
            }

            abstract class FakeComposeNativeExtension @Inject constructor(objects: ObjectFactory) {
                val linuxX64LibraryDirectories: ConfigurableFileCollection = objects.fileCollection()
                val macosArm64LibraryDirectories: ConfigurableFileCollection = objects.fileCollection()
            }

            val customLinuxLibDir = layout.buildDirectory.dir("custom-linux-libs").get().asFile.apply { mkdirs() }
            val fakeCompose = extensions.create("composeNativeApplication", FakeComposeNativeExtension::class.java)
            fakeCompose.linuxX64LibraryDirectories.from(customLinuxLibDir)

            tasks.register("linuxX64AggregateResources")

            runtimeLoaderHost {
                openWorld.set(true)
                releaseMode.set(true)
                entryPoint.set("com.example.main")
                executableName.set("echo.kexe")
                executableNames.put("mingwX64", "echo.exe")
                hostSdkExportDirectory.set(file(${quotePath(sdkExportRoot)}))
                runArguments.set(listOf("--flag", "value"))
                runEnvironment.put("ECHO_TEST_ENV", "enabled")
            }

            kotlin {
                linuxX64()
                mingwX64()
                macosArm64()
            }
            """.trimIndent()
        )

        projectDir.resolve("noResourcesApp").mkdirs()
        projectDir.resolve("noResourcesApp/build.gradle.kts").writeText(
            """
            plugins {
                kotlin("multiplatform")
                id("dev.brahmkshatriya.runtime-loader.host")
            }

            tasks.register("linuxX64AggregateResources")

            runtimeLoaderHost {
                openWorld.set(true)
                stageComposeResources.set(false)
                entryPoint.set("com.example.main")
            }

            kotlin {
                linuxX64()
            }
            """.trimIndent()
        )

        projectDir.resolve("build.gradle.kts").writeText(
            """
            import dev.brahmkshatriya.runtimeloader.gradle.BuildNativeRuntimeLoaderTask
            import org.gradle.api.tasks.Copy
            import org.gradle.api.tasks.Exec

            plugins {
                kotlin("multiplatform") version "2.5.0" apply false
                id("dev.brahmkshatriya.runtime-loader.host") apply false
            }

            evaluationDependsOnChildren()

            tasks.register("verifyOpenWorldDsl") {
                doLast {
                    val app = project(":openWorldApp")

                    val linuxBuild = app.tasks.getByName("runtimeLoaderNativeBuildLinuxX64") as BuildNativeRuntimeLoaderTask
                    val linuxLinkerOpts = linuxBuild.nativeLinkerOptions.get()
                    check("-lEGL" in linuxLinkerOpts) { "Expected -lEGL in ${'$'}linuxLinkerOpts" }
                    val customLinuxLibDir = app.layout.buildDirectory.dir("custom-linux-libs").get().asFile.absolutePath
                    check(customLinuxLibDir in linuxBuild.nativeLinkDirectories.get()) {
                        "Expected custom Linux lib dir in ${'$'}{linuxBuild.nativeLinkDirectories.get()}"
                    }

                    val macosBuild = app.tasks.getByName("runtimeLoaderNativeBuildMacosArm64") as BuildNativeRuntimeLoaderTask
                    check("-lSDL3" in macosBuild.nativeLinkerOptions.get()) {
                        "Expected -lSDL3 in ${'$'}{macosBuild.nativeLinkerOptions.get()}"
                    }

                    val stageTask = app.tasks.findByName("runtimeLoaderStageResourcesLinuxX64") as? Copy
                    check(stageTask != null) { "Expected runtimeLoaderStageResourcesLinuxX64 task" }
                    check(app.tasks.findByName("runtimeLoaderStageResourcesMingwX64") == null)

                    val exportLinux = app.tasks.findByName("runtimeLoaderExportHostSdkLinuxX64") as? Copy
                    check(exportLinux != null) { "Expected runtimeLoaderExportHostSdkLinuxX64 task" }
                    check(exportLinux.destinationDir.canonicalFile == file(${quotePath(File(sdkExportRoot, "linuxX64"))}).canonicalFile) {
                        "Unexpected SDK export destination: ${'$'}{exportLinux.destinationDir}"
                    }

                    val runLinux = app.tasks.findByName("runtimeLoaderNativeRunLinuxX64") as? Exec
                    check(runLinux != null) { "Expected runtimeLoaderNativeRunLinuxX64 task" }
                    val expectedLinuxExe = app.layout.buildDirectory.file("runtime-loader/linuxX64/out/echo.kexe").get().asFile
                    val expectedResourcesDir = app.layout.buildDirectory.dir("runtime-loader/linuxX64/out/resources").get().asFile
                    check(runLinux.executable == expectedLinuxExe.absolutePath) {
                        "Unexpected linux executable: ${'$'}{runLinux.executable}"
                    }
                    check(runLinux.workingDir.canonicalFile == expectedLinuxExe.parentFile.canonicalFile)
                    check(runLinux.args == listOf("--flag", "value")) { "Unexpected args: ${'$'}{runLinux.args}" }
                    check(runLinux.environment["ECHO_TEST_ENV"] == "enabled")
                    check(runLinux.environment["COMPOSE_RESOURCE_ROOT"] == expectedResourcesDir.absolutePath)

                    val runWindows = app.tasks.findByName("runtimeLoaderNativeRunMingwX64") as? Exec
                    check(runWindows != null) { "Expected runtimeLoaderNativeRunMingwX64 task" }
                    val expectedWinExe = app.layout.buildDirectory.file("runtime-loader/mingwX64/out/echo.exe").get().asFile
                    check(runWindows.executable == expectedWinExe.absolutePath)
                    check("COMPOSE_RESOURCE_ROOT" !in runWindows.environment)

                    val runAlias = app.tasks.getByName("runtimeLoaderNativeRun")
                    check(runAlias.enabled) { "Expected runtimeLoaderNativeRun enabled for open-world host" }
                    check(runLinux in runAlias.taskDependencies.getDependencies(runAlias)) {
                        "Expected runtimeLoaderNativeRun to depend on runtimeLoaderNativeRunLinuxX64"
                    }
                    check(!app.tasks.getByName("runtimeLoaderNativeSmoke").enabled)
                    check(!app.tasks.getByName("runtimeLoaderNativeVerify").enabled)
                    check(!app.tasks.getByName("runtimeLoaderNativeIntegrationTest").enabled)

                    val noResApp = project(":noResourcesApp")
                    check(noResApp.tasks.findByName("runtimeLoaderStageResourcesLinuxX64") == null)
                    check(noResApp.tasks.findByName("runtimeLoaderExportHostSdkLinuxX64") == null)
                    val noResRun = noResApp.tasks.getByName("runtimeLoaderNativeRunLinuxX64") as Exec
                    check("COMPOSE_RESOURCE_ROOT" !in noResRun.environment)
                }
            }
            """.trimIndent()
        )

        GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments("verifyOpenWorldDsl", "--no-configuration-cache")
            .build()
    }

    @Test
    fun `konan program output helper normalizes extensionless host executables`() {
        val dir = createTempDirectory("runtime-loader-konan-output-test").toFile()
        try {
            val linuxTarget = File(dir, "echo")
            val linuxKonan = konanProgramOutputFile(linuxTarget, ".kexe")
            check(linuxKonan == File(dir, "echo.kexe")) { "Expected echo.kexe, got $linuxKonan" }
            check(konanProgramOutputFile(File(dir, "echo.kexe"), ".kexe") == File(dir, "echo.kexe"))
            check(konanProgramOutputFile(File(dir, "echo.exe"), ".exe") == File(dir, "echo.exe"))
            check(konanProgramOutputFile(File(dir, "echo"), ".exe") == File(dir, "echo.exe"))

            linuxKonan.writeText("fake-elf")
            val dsymDir = File(dir, "echo.kexe.dSYM").apply { mkdirs() }
            File(dsymDir, "Contents").writeText("symbols")

            finalizeKonanProgramOutput(linuxKonan, linuxTarget)

            check(linuxTarget.isFile && linuxTarget.readText() == "fake-elf")
            check(!linuxKonan.exists())
            check(File(dir, "echo.dSYM/Contents").isFile)
            check(!dsymDir.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `fast KLIB manifest reader parses directory and zipped KLIBs`() {
        val dir = createTempDirectory("runtime-loader-klib-manifest-test").toFile()
        try {
            val manifestBody = """
                unique_name=dev.brahmkshatriya.echo\:lib
                depends=io.ktor\:ktor-client-core stdlib
            """.trimIndent() + "\n"

            val dirKlib = File(dir, "unpacked-lib").apply {
                File(this, "default").mkdirs()
                File(this, "default/manifest").writeText(manifestBody)
            }
            val parsedDir = readKlibManifest(dirKlib)
            check(parsedDir?.name == "dev.brahmkshatriya.echo:lib") { "Unexpected dir KLIB: $parsedDir" }
            check(parsedDir?.depends == listOf("io.ktor:ktor-client-core", "stdlib"))

            val zipKlib = File(dir, "packed-lib.klib")
            ZipOutputStream(zipKlib.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("default/manifest"))
                zip.write(manifestBody.toByteArray())
                zip.closeEntry()
            }
            val parsedZip = readKlibManifest(zipKlib)
            check(parsedZip?.name == "dev.brahmkshatriya.echo:lib") { "Unexpected zip KLIB: $parsedZip" }
            check(parsedZip?.depends == listOf("io.ktor:ktor-client-core", "stdlib"))

            check(staticCacheWorkerCount(dirtyCount = 1, availableProcessors = 16) == 1)
            check(staticCacheWorkerCount(dirtyCount = 10, availableProcessors = 16) == 4)
            check(staticCacheWorkerCount(dirtyCount = 10, availableProcessors = 4) == 3)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun quotePath(file: File): String =
        "\"" + file.absolutePath.replace("\\", "\\\\") + "\""
}
