package dev.brahmkshatriya.runtimeloader.gradle

import org.gradle.api.GradleException
import java.io.File

internal data class OpenWorldExportPolicy(
    val libraries: List<String> = emptyList(),
    val symbolFilters: Map<String, List<String>> = emptyMap(),
    val excludeSymbols: List<String> = emptyList(),
) {
    fun includesLibrary(klibUniqueName: String): Boolean {
        if (libraries.isEmpty()) return true
        return libraries.any { pattern ->
            if (pattern.endsWith("*")) {
                klibUniqueName.startsWith(pattern.dropLast(1))
            } else {
                klibUniqueName == pattern
            }
        }
    }

    fun includesSymbol(klibUniqueName: String, symbol: String): Boolean {
        if (excludeSymbols.any { it in symbol }) return false
        val filters = symbolFilters[klibUniqueName] ?: return true
        if (filters.isEmpty()) return true
        return filters.any { it in symbol }
    }

    companion object {
        val All: OpenWorldExportPolicy = OpenWorldExportPolicy()
    }
}

internal interface NativeRuntimeLoaderBackend {
    val target: String
    val sharedLibraryExtension: String
    val requiresHostBeforeModules: Boolean get() = false

    fun requireTools()

    fun runtimeFiles(): List<File> = emptyList()

    fun linkModule(
        module: Klib,
        moduleArchive: File,
        output: File,
        workDirectory: File,
        hostExecutable: File?,
        linkDirectories: List<File>,
        log: (String) -> Unit,
        releaseMode: Boolean = false,
    ): File

    fun prepareHostCaches(
        resolved: ResolvedGraph,
        staticCache: File,
        hybridCache: File,
        moduleLibraries: List<File>,
        log: (String) -> Unit,
        exportPolicy: OpenWorldExportPolicy = OpenWorldExportPolicy.All,
    )

    fun linkHost(
        graph: Map<String, Klib>,
        order: List<String>,
        konanc: File,
        hybridCache: File,
        hostKlib: File,
        entryPoint: String,
        output: File,
        moduleLibraries: List<File>,
        linkDirectories: List<File>,
        linkerOptions: List<String>,
        log: (String) -> Unit,
        releaseMode: Boolean = false,
    ): File
}

internal fun backendFor(target: String, konanHome: File): NativeRuntimeLoaderBackend = when (target) {
    "linux_x64", "linux_arm64" -> LinuxElfRuntimeLoaderBackend(target, konanHome)
    "mingw_x64" -> WindowsPeRuntimeLoaderBackend(konanHome)
    "macos_x64", "macos_arm64", "ios_arm64" -> AppleMachORuntimeLoaderBackend(target)
    else -> error("Kotlin/Native runtime-loader backend is not implemented for $target")
}

internal fun konanProgramOutputFile(output: File, defaultSuffix: String): File =
    if (output.name.endsWith(defaultSuffix, ignoreCase = defaultSuffix == ".exe")) {
        output
    } else {
        File(output.parentFile, "${output.name}$defaultSuffix")
    }

internal fun finalizeKonanProgramOutput(konanOutput: File, output: File) {
    if (konanOutput == output) return
    if (!konanOutput.isFile) {
        throw GradleException("Expected Kotlin/Native host executable at ${konanOutput.absolutePath}")
    }
    output.delete()
    if (!konanOutput.renameTo(output)) {
        konanOutput.copyTo(output, overwrite = true)
        konanOutput.delete()
    }
    output.setExecutable(true, false)
    val dsym = File("${konanOutput.absolutePath}.dSYM")
    if (dsym.exists()) {
        val targetDsym = File("${output.absolutePath}.dSYM")
        targetDsym.deleteRecursively()
        if (!dsym.renameTo(targetDsym)) {
            dsym.copyRecursively(targetDsym, overwrite = true)
            dsym.deleteRecursively()
        }
    }
}
