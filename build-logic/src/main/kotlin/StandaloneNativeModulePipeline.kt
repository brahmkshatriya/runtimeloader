package dev.brahmkshatriya.runtimeloader.gradle

import org.gradle.api.GradleException
import java.io.File
import java.security.MessageDigest
import java.util.Properties

public data class StandaloneNativeModuleResult(
    val sharedLibrary: File,
    val manifest: File,
    val target: String,
    val hostAbi: String,
)

/**
 * Compiles and links an external Kotlin/Native module KLIB against a previously built
 * Runtime Loader Host SDK (`host-sdk.properties`) without requiring the host and module
 * to live in the same Gradle build.
 */
public object StandaloneNativeModulePipeline {
    public fun build(
        hostSdkPropertiesFile: File,
        moduleId: String,
        moduleKlib: File,
        outputFile: File,
        workDirectory: File,
        linkDirectories: List<File> = emptyList(),
        log: (String) -> Unit = {},
    ): StandaloneNativeModuleResult {
        require(moduleId.isNotBlank() && '\n' !in moduleId && '=' !in moduleId) {
            "Invalid module id: $moduleId"
        }
        if (!hostSdkPropertiesFile.isFile) {
            throw GradleException("Runtime Loader Host SDK descriptor not found: $hostSdkPropertiesFile")
        }
        if (!moduleKlib.exists()) {
            throw GradleException("Module KLIB not found: $moduleKlib")
        }

        val sdk = readHostSdk(hostSdkPropertiesFile)
        val backend = backendFor(sdk.target, sdk.konanHome)
        backend.requireTools()
        require(outputFile.name.endsWith(".${backend.sharedLibraryExtension}")) {
            "${backend.target} module output must end in .${backend.sharedLibraryExtension}: ${outputFile.name}"
        }

        workDirectory.mkdirs()
        val konanc = resolveStandaloneKonanc(sdk.target, sdk.konanHome, workDirectory, log)
        val moduleInfo = inspectKlib(sdk.konanHome, moduleKlib)
        val moduleCacheRoot = File(workDirectory, "module-cache").apply { mkdirs() }
        cacheDir(moduleCacheRoot, moduleInfo.name, sdk.target).deleteRecursively()

        val compileCmd = mutableListOf(
            konanc.absolutePath,
            "-target", sdk.target,
        )
        compileCmd += targetStaticCacheCompilerArgs(sdk.target)
        if (sdk.releaseMode) {
            compileCmd += "-Xbinary=smallBinary=true"
        } else {
            compileCmd += "-g"
        }
        compileCmd += listOf(
            "-produce", "static_cache",
            "-Xadd-cache=${moduleInfo.path.absolutePath}",
            "-Xcache-directory=${moduleCacheRoot.absolutePath}",
        )
        sdk.orderedKlibs.forEach { (name, klibPath) ->
            val depCache = cacheDir(sdk.staticCacheDir, name, sdk.target)
            if (!depCache.isDirectory) {
                throw GradleException("Host SDK static cache directory missing for '$name': $depCache")
            }
            compileCmd += listOf(
                "-library", klibPath.absolutePath,
                "-Xcached-library=${klibPath.absolutePath},${depCache.absolutePath}",
            )
        }
        log("building standalone module '${moduleInfo.name}' against host SDK (${sdk.target})")
        runCommand(compileCmd)

        val moduleArchive = cacheArchive(moduleCacheRoot, moduleInfo.name, sdk.target)
            ?: throw GradleException("Module static cache was not produced: ${moduleInfo.name}")
        val hostExe = if (backend.requiresHostBeforeModules) sdk.hostExecutable else null
        val sharedLibrary = backend.linkModule(
            module = moduleInfo,
            moduleArchive = moduleArchive,
            output = outputFile,
            workDirectory = workDirectory,
            hostExecutable = hostExe,
            linkDirectories = linkDirectories,
            log = log,
            releaseMode = sdk.releaseMode,
        )
        val moduleFingerprint = sha256Text(
            "klib=${sha256Path(moduleInfo.path)}\ncache=${sha256Path(moduleArchive)}\n"
        )
        val manifestFile = if (sharedLibrary.isDirectory) {
            File(sharedLibrary, sharedLibrary.nameWithoutExtension + ".runtime-loader.properties")
        } else {
            File(sharedLibrary.absolutePath + ".runtime-loader.properties")
        }
        writeManifest(
            file = manifestFile,
            values = linkedMapOf(
                "formatVersion" to "1",
                "moduleId" to moduleId,
                "target" to sdk.target,
                "kotlinVersion" to sdk.kotlinVersion,
                "hostAbi" to sdk.hostAbi,
                "moduleFingerprint" to moduleFingerprint,
                "dependencyFingerprint" to sdk.dependencyFingerprint,
            ),
        )
        return StandaloneNativeModuleResult(
            sharedLibrary = sharedLibrary,
            manifest = manifestFile,
            target = sdk.target,
            hostAbi = sdk.hostAbi,
        )
    }

    private data class HostSdkDescriptor(
        val target: String,
        val kotlinVersion: String,
        val konanHome: File,
        val hostAbi: String,
        val dependencyFingerprint: String,
        val staticCacheDir: File,
        val hostExecutable: File,
        val orderedKlibs: List<Pair<String, File>>,
        val releaseMode: Boolean,
    )

    private fun readHostSdk(file: File): HostSdkDescriptor {
        val props = Properties().apply { file.inputStream().use(::load) }
        fun required(key: String): String = props.getProperty(key)?.takeIf(String::isNotBlank)
            ?: throw GradleException("Host SDK descriptor $file is missing '$key'")

        val target = required("target")
        val kotlinVersion = required("kotlinVersion")
        val konanHome = File(required("konanHome"))
        val staticCacheDir = File(required("staticCacheDir"))
        val hostExecutable = File(required("hostExecutable"))
        val count = required("orderCount").toIntOrNull()
            ?: throw GradleException("Invalid orderCount in $file")
        val ordered = (0 until count).map { idx ->
            required("order.$idx") to File(required("klib.$idx"))
        }
        if (!konanHome.isDirectory) {
            throw GradleException("Host SDK konanHome does not exist: $konanHome")
        }
        if (!staticCacheDir.isDirectory) {
            throw GradleException("Host SDK staticCacheDir does not exist: $staticCacheDir")
        }
        return HostSdkDescriptor(
            target = target,
            kotlinVersion = kotlinVersion,
            konanHome = konanHome,
            hostAbi = required("hostAbi"),
            dependencyFingerprint = required("dependencyFingerprint"),
            staticCacheDir = staticCacheDir,
            hostExecutable = hostExecutable,
            orderedKlibs = ordered,
            releaseMode = props.getProperty("releaseMode")?.toBooleanStrictOrNull() ?: false,
        )
    }

    private fun resolveStandaloneKonanc(
        target: String,
        konanHome: File,
        workDirectory: File,
        log: (String) -> Unit,
    ): File {
        if (target == "mingw_x64") {
            log("using Runtime Loader's isolated MinGW cache-enabled Kotlin/Native compiler patch")
            return prepareMingwCacheEnabledCompiler(konanHome, workDirectory).executable
        }
        return resolveKonanTool(konanHome, "kotlinc-native").also {
            if (!it.isFile) throw GradleException("Kotlin/Native compiler is missing: $it")
        }
    }

    private fun inspectKlib(konanHome: File, path: File): Klib {
        val canonical = path.canonicalFile
        val klibTool = resolveKonanTool(konanHome, "klib")
        val text = runCommand(listOf(klibTool.absolutePath, "info", canonical.absolutePath), capture = true).output
        val name = Regex("(?m)^  unique_name=(.*)$").find(text)?.groupValues?.get(1)
            ?: throw GradleException("KLIB has no unique_name: $canonical")
        val depends = Regex("(?m)^  depends=(.*)$").find(text)
            ?.groupValues?.get(1)
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.split(Regex("\\s+"))
            .orEmpty()
        return Klib(name, canonical, depends)
    }

    private fun writeManifest(file: File, values: Map<String, String>) {
        file.parentFile.mkdirs()
        file.writeText(values.entries.joinToString(separator = "\n", postfix = "\n") { (k, v) -> "$k=$v" })
    }

    private fun sha256Text(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun sha256Path(path: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        if (path.isFile) {
            digest.update(path.name.toByteArray())
            digestFile(digest, path)
        } else if (path.isDirectory) {
            path.walkTopDown().filter(File::isFile)
                .sortedBy { it.relativeTo(path).invariantSeparatorsPath }
                .forEach { file ->
                    digest.update(file.relativeTo(path).invariantSeparatorsPath.toByteArray())
                    digest.update(0)
                    digestFile(digest, file)
                }
        } else {
            throw GradleException("Cannot fingerprint missing path: $path")
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun digestFile(digest: MessageDigest, file: File) {
        file.inputStream().use { stream ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
    }
}
