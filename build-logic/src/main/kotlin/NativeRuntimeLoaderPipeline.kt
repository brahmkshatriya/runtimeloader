package dev.brahmkshatriya.runtimeloader.gradle

import org.gradle.api.GradleException
import java.io.File
import java.security.MessageDigest
import java.util.Properties
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.zip.ZipFile

internal class NativeRuntimeLoaderPipeline(
    private val rootDirectory: File,
    private val workDirectory: File,
    outputDirectory: File,
    private val target: String,
    private val openWorld: Boolean = false,
    private val releaseMode: Boolean = false,
    private val exportPolicy: OpenWorldExportPolicy = OpenWorldExportPolicy.All,
    private val hostLibraries: List<File>,
    private val hostKlib: File,
    private val modules: List<ModuleBuildInput>,
    private val entryPoint: String,
    private val executableName: String,
    private val linkDirectories: List<File>,
    private val linkerOptions: List<String>,
    private val resolvedVersionEvidence: Map<String, Set<String>>,
    private val resolveMissingKlibs: (String, Set<String>) -> List<File>,
    private val log: (String) -> Unit,
) {
    private val staticCache = File(workDirectory, "static-cache")
    private val hybridCache = File(workDirectory, "hybrid-cache")
    private val out = outputDirectory
    private val graphFile = File(workDirectory, "graph.properties")
    private lateinit var konanHome: File
    private lateinit var konanc: File
    private lateinit var compilerJar: File
    private lateinit var inspector: KlibInspector
    private lateinit var backend: NativeRuntimeLoaderBackend

    fun build(): NativeRuntimeLoaderOutputs {
        if (modules.isEmpty() && !openWorld) {
            throw GradleException("At least one runtime-loader module must be configured")
        }
        modules.forEach {
            require(it.id.isNotBlank() && '\n' !in it.id && '=' !in it.id) { "Invalid module id: ${it.id}" }
        }

        val rawInitialPaths = (hostLibraries + hostKlib).map { it.canonicalFile }.distinct()
        konanHome = detectKonanHome(rawInitialPaths)
        if (target == "mingw_x64") {
            val patched = prepareMingwCacheEnabledCompiler(konanHome, workDirectory)
            konanc = patched.executable
            compilerJar = patched.compilerJar
            log("using Runtime Loader's isolated MinGW cache-enabled Kotlin/Native compiler patch")
        } else {
            konanc = resolveKonanTool(konanHome, "kotlinc-native")
            compilerJar = File(konanHome, "konan/lib/kotlin-native-compiler-embeddable.jar")
        }
        inspector = KlibInspector(konanHome)
        backend = backendFor(target, konanHome)
        backend.requireTools()
        modules.forEach {
            require(it.outputName.endsWith(".${backend.sharedLibraryExtension}")) {
                "${backend.target} module output must end in .${backend.sharedLibraryExtension}: ${it.outputName}"
            }
        }
        if (!konanc.isFile) throw GradleException("Kotlin/Native compiler is missing: $konanc")

        val initialPaths = filterInitialPaths(rawInitialPaths)
        val moduleCache = gradleModuleCache(rawInitialPaths)
        val resolved = resolveFullGraph(initialPaths, moduleCache)
        val order = topoOrder(resolved.graph)
        val kotlinVersion = compilerVersion()
        if (kotlinVersion != RUNTIME_LOADER_SUPPORTED_KOTLIN_VERSION) {
            throw GradleException(
                "Runtime Loader 0.1.x requires Kotlin/Native $RUNTIME_LOADER_SUPPORTED_KOTLIN_VERSION; " +
                    "the resolved compiler is $kotlinVersion at $konanHome"
            )
        }
        val compilerCacheIdentity = compilerCacheIdentity(kotlinVersion)
        val invalidated = prepareCacheRoot(resolved, compilerCacheIdentity)
        buildHostCaches(resolved.graph, order, invalidated)

        val dependencyFingerprint = dependencyFingerprint(resolved.graph)
        val hostAbi = sha256Text(
            buildString {
                appendLine("formatVersion=1")
                appendLine("target=$target")
                appendLine("kotlinVersion=$kotlinVersion")
                appendLine("entryPoint=$entryPoint")
                appendLine("dependencyFingerprint=$dependencyFingerprint")
            }
        )

        out.mkdirs()
        val moduleCaches = modules.map { input ->
            buildModuleCache(input, resolved.graph, order)
        }
        val executableFile = File(out, executableName)
        val linkedModules: List<LinkedModule>
        val executable: File
        if (backend.requiresHostBeforeModules) {
            backend.prepareHostCaches(
                resolved = resolved,
                staticCache = staticCache,
                hybridCache = hybridCache,
                moduleLibraries = moduleCaches.map { it.archive },
                log = log,
                exportPolicy = exportPolicy,
            )
            executable = backend.linkHost(
                graph = resolved.graph,
                order = order,
                konanc = konanc,
                hybridCache = hybridCache,
                hostKlib = hostKlib,
                entryPoint = entryPoint,
                output = executableFile,
                moduleLibraries = moduleCaches.map { it.archive },
                linkDirectories = linkDirectories,
                linkerOptions = linkerOptions,
                log = log,
                releaseMode = releaseMode,
            )
            linkedModules = moduleCaches.map { cached ->
                val sharedLibrary = backend.linkModule(
                    module = cached.module,
                    moduleArchive = cached.archive,
                    output = File(out, cached.input.outputName),
                    workDirectory = workDirectory,
                    hostExecutable = executable,
                    linkDirectories = linkDirectories,
                    log = log,
                    releaseMode = releaseMode,
                )
                LinkedModule(cached.input, cached.module, cached.archive, sharedLibrary)
            }
        } else {
            linkedModules = moduleCaches.map { cached ->
                val sharedLibrary = backend.linkModule(
                    module = cached.module,
                    moduleArchive = cached.archive,
                    output = File(out, cached.input.outputName),
                    workDirectory = workDirectory,
                    hostExecutable = null,
                    linkDirectories = linkDirectories,
                    log = log,
                    releaseMode = releaseMode,
                )
                LinkedModule(cached.input, cached.module, cached.archive, sharedLibrary)
            }
            backend.prepareHostCaches(
                resolved = resolved,
                staticCache = staticCache,
                hybridCache = hybridCache,
                moduleLibraries = linkedModules.map { it.sharedLibrary },
                log = log,
                exportPolicy = exportPolicy,
            )
            executable = backend.linkHost(
                graph = resolved.graph,
                order = order,
                konanc = konanc,
                hybridCache = hybridCache,
                hostKlib = hostKlib,
                entryPoint = entryPoint,
                output = executableFile,
                moduleLibraries = moduleCaches.map { it.archive },
                linkDirectories = linkDirectories,
                linkerOptions = linkerOptions,
                log = log,
                releaseMode = releaseMode,
            )
        }

        backend.runtimeFiles().forEach { runtimeFile ->
            val destination = File(out, runtimeFile.name)
            runtimeFile.copyTo(destination, overwrite = true)
            log("runtime: $destination")
        }

        val hostManifest = File(out, "runtime-loader-host.properties")
        writeProperties(
            hostManifest,
            linkedMapOf(
                "formatVersion" to "1",
                "target" to target,
                "kotlinVersion" to kotlinVersion,
                "hostAbi" to hostAbi,
                "dependencyFingerprint" to dependencyFingerprint,
            ),
        )
        val hostSdkManifest = File(out, "host-sdk.properties")
        writeProperties(
            hostSdkManifest,
            buildHostSdkProperties(
                target = target,
                kotlinVersion = kotlinVersion,
                konanHome = konanHome,
                hostAbi = hostAbi,
                dependencyFingerprint = dependencyFingerprint,
                staticCache = staticCache,
                executable = executable,
                graph = resolved.graph,
                order = order,
            ),
        )
        if (executable.isDirectory && executable.extension == "framework") {
            hostManifest.copyTo(File(executable, hostManifest.name), overwrite = true)
        }

        val artifacts = linkedModules.map { linked ->
            val moduleFingerprint = sha256Text(
                "klib=${sha256Path(linked.module.path)}\ncache=${sha256Path(linked.archive)}\n"
            )
            val manifest = if (linked.sharedLibrary.isDirectory) {
                File(linked.sharedLibrary, linked.sharedLibrary.nameWithoutExtension + ".runtime-loader.properties")
            } else {
                File(linked.sharedLibrary.absolutePath + ".runtime-loader.properties")
            }
            writeProperties(
                manifest,
                linkedMapOf(
                    "formatVersion" to "1",
                    "moduleId" to linked.input.id,
                    "target" to target,
                    "kotlinVersion" to kotlinVersion,
                    "hostAbi" to hostAbi,
                    "moduleFingerprint" to moduleFingerprint,
                    "dependencyFingerprint" to dependencyFingerprint,
                ),
            )
            ModuleBuildArtifact(linked.input.id, linked.module, linked.archive, linked.sharedLibrary, manifest)
        }

        log("host ABI: $hostAbi")
        log("host:   $executable")
        artifacts.forEach { log("module '${it.id}': ${it.sharedLibrary}") }
        return NativeRuntimeLoaderOutputs(executable, hostManifest, artifacts)
    }

    private fun compilerVersion(): String {
        val properties = Properties().apply {
            File(konanHome, "konan/konan.properties").inputStream().use(::load)
        }
        return properties.getProperty("compilerVersion")
            ?: throw GradleException("Kotlin/Native compilerVersion is missing from konan.properties")
    }

    private fun compilerCacheIdentity(version: String): String {
        if (!compilerJar.isFile) {
            throw GradleException("Kotlin/Native compiler JAR is missing: $compilerJar")
        }
        val cachePolicy = when (target) {
            "mingw_x64" -> "all-build-selective-link-v1"
            "linux_arm64" -> "all-gc-sections-v1"
            else -> "all-v1"
        }
        return sha256Text(
            buildString {
                appendLine("version=$version")
                appendLine("target=$target")
                appendLine("konanHome=${konanHome.canonicalPath}")
                appendLine("compilerJar=${sha256Path(compilerJar)}")
                appendLine("releaseMode=$releaseMode")
                appendLine("cachePolicy=$cachePolicy")
            }
        )
    }

    private fun dependencyFingerprint(graph: Map<String, Klib>): String = sha256Text(
        buildString {
            for ((key, value) in graph.toSortedMap()) {
                val archive = cacheArchive(staticCache, key, target)
                    ?: throw GradleException("Host cache is missing while fingerprinting: $key")
                append(key)
                append('=')
                append(sha256Path(value.path))
                append(':')
                append(sha256Path(archive))
                append('\n')
            }
        }
    )

    private fun buildHostSdkProperties(
        target: String,
        kotlinVersion: String,
        konanHome: File,
        hostAbi: String,
        dependencyFingerprint: String,
        staticCache: File,
        executable: File,
        graph: Map<String, Klib>,
        order: List<String>,
    ): Map<String, String> = linkedMapOf<String, String>().apply {
        put("formatVersion", "1")
        put("target", target)
        put("kotlinVersion", kotlinVersion)
        put("konanHome", konanHome.canonicalPath)
        put("hostAbi", hostAbi)
        put("dependencyFingerprint", dependencyFingerprint)
        put("staticCacheDir", staticCache.canonicalPath)
        put("hostExecutable", executable.canonicalPath)
        put("releaseMode", releaseMode.toString())
        put("orderCount", order.size.toString())
        order.forEachIndexed { idx, name ->
            put("order.$idx", name)
            put("klib.$idx", graph.getValue(name).path.canonicalPath)
        }
    }

    private fun writeProperties(file: File, values: Map<String, String>) {
        file.parentFile.mkdirs()
        file.writeText(values.entries.joinToString(separator = "\n", postfix = "\n") { (key, value) -> "$key=$value" })
    }

    private fun sha256Text(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).toHex()

    private fun sha256Path(path: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        if (path.isFile) {
            digest.update(path.name.toByteArray())
            path.inputStream().use { stream ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
        } else if (path.isDirectory) {
            path.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(path).invariantSeparatorsPath }.forEach { file ->
                digest.update(file.relativeTo(path).invariantSeparatorsPath.toByteArray())
                digest.update(0)
                file.inputStream().use { stream ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                    }
                }
            }
        } else {
            throw GradleException("Cannot fingerprint missing path: $path")
        }
        return digest.digest().toHex()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun detectKonanHome(paths: List<File>): File {
        paths.forEach { library ->
            val normalized = library.invariantSeparatorsPath
            if ("/klib/common/stdlib" in normalized && "kotlin-native-prebuilt-" in normalized) {
                return library.canonicalFile.parentFile.parentFile.parentFile
            }
        }
        throw GradleException("Could not derive Kotlin/Native home from the resolved stdlib KLIB")
    }

    private inner class KlibInspector(home: File) {
        private val klibTool = resolveKonanTool(home, "klib")
        private val cache = mutableMapOf<File, Klib>()

        fun info(path: File): Klib {
            val canonical = path.canonicalFile
            return cache.getOrPut(canonical) {
                readKlibManifest(canonical) ?: inspectViaKlibTool(canonical)
            }
        }

        private fun inspectViaKlibTool(canonical: File): Klib {
            val text = runCommand(
                listOf(klibTool.absolutePath, "info", canonical.absolutePath),
                capture = true,
            ).output
            val name = Regex("(?m)^  unique_name=(.*)$").find(text)?.groupValues?.get(1)
                ?: throw GradleException("KLIB has no unique_name: $canonical")
            val depends = Regex("(?m)^  depends=(.*)$").find(text)
                ?.groupValues?.get(1)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.split(Regex("\\s+"))
                .orEmpty()
            return Klib(name, canonical, depends)
        }
    }

    private fun gradleModuleCache(paths: List<File>): File {
        val marker = "/caches/modules-2/files-2.1/"
        for (path in paths) {
            val value = path.invariantSeparatorsPath
            val index = value.indexOf(marker)
            if (index >= 0) return File(value.substring(0, index + marker.length - 1))
        }
        val fallback = File(System.getProperty("user.home"), ".gradle/caches/modules-2/files-2.1")
        if (fallback.isDirectory) return fallback
        throw GradleException("Could not locate Gradle's modules-2/files-2.1 cache")
    }

    private fun cinteropParentUniqueName(uniqueName: String): String? {
        if (':' !in uniqueName) return null
        val group = uniqueName.substringBefore(':')
        val module = uniqueName.substringAfter(':')
        val parentModule = module.substringBefore("-cinterop-", missingDelimiterValue = "")
        return parentModule.takeIf(String::isNotEmpty)?.let { "$group:$it" }
    }

    private fun cachedMavenVersion(path: File): String? {
        val marker = "/caches/modules-2/files-2.1/"
        val normalized = path.invariantSeparatorsPath
        val index = normalized.indexOf(marker)
        if (index < 0) return null
        val relative = normalized.substring(index + marker.length)
        return relative.split('/').getOrNull(2)?.takeIf(String::isNotEmpty)
    }

    private fun findMavenKlib(uniqueName: String, evidence: Set<String>, moduleCache: File): File? {
        if (':' !in uniqueName) throw GradleException("Missing non-Maven KLIB identity: $uniqueName")
        val group = uniqueName.substringBefore(':')
        val module = uniqueName.substringAfter(':')
        val parentModule = cinteropParentUniqueName(uniqueName)?.substringAfter(':')
        val groupDir = File(moduleCache, group)
        val suffix = when (target) {
            "linux_x64" -> "linuxx64"
            "linux_arm64" -> "linuxarm64"
            "mingw_x64" -> "mingwx64"
            "macos_x64" -> "macosx64"
            "macos_arm64" -> "macosarm64"
            "ios_arm64" -> "iosarm64"
            else -> throw GradleException("Unsupported runtime-loader target: $target")
        }
        val artifactModules = listOfNotNull(module, parentModule).distinct()
        val artifactDirs = artifactModules.flatMap { artifactModule ->
            listOf(File(groupDir, "$artifactModule-$suffix"), File(groupDir, artifactModule))
        }.distinct()
        val availableVersions = artifactDirs.flatMap { dir ->
            dir.listFiles()?.filter { it.isDirectory }?.map { it.name }.orEmpty()
        }
        // KLIB manifests sometimes retain an upstream compatibility-module unique name/version
        // even when Gradle substituted the concrete platform implementation. Prefer the version
        // evidenced by the resolved graph, but allow another cached version with the exact same
        // KLIB unique name for these empty compatibility shims.
        val versions = (evidence + availableVersions)
            .distinct()
            .sortedWith { left, right ->
                val byEvidence = (right in evidence).compareTo(left in evidence)
                if (byEvidence != 0) byEvidence else naturalVersionComparator.compare(right, left)
            }

        val candidates = mutableListOf<Pair<String, File>>()
        versions.forEach { version ->
            artifactDirs.forEach { artifactDir ->
                val versionDir = File(artifactDir, version)
                if (!versionDir.isDirectory) return@forEach
                versionDir.walkTopDown().maxDepth(2)
                    .filter { it.isFile && it.extension == "klib" }
                    .forEach { candidate ->
                        runCatching { inspector.info(candidate) }.getOrNull()
                            ?.takeIf { it.name == uniqueName }
                            ?.let { candidates += version to candidate }
                    }
            }
        }
        if (candidates.isEmpty()) {
            candidates += findMavenLocalKlibs(group, artifactModules, suffix, versions, uniqueName)
        }
        if (candidates.isEmpty() && evidence.isNotEmpty()) {
            resolveMissingKlibs(uniqueName, evidence).forEach { candidate ->
                runCatching { inspector.info(candidate) }.getOrNull()
                    ?.takeIf { it.name == uniqueName }
                    ?.let { candidates += evidence.maxWithOrNull(naturalVersionComparator)!! to candidate }
            }
        }
        if (candidates.isEmpty()) return null
        return candidates.maxWithOrNull { a, b -> naturalVersionComparator.compare(a.first, b.first) }!!.second
    }

    private fun findMavenLocalKlibs(
        group: String,
        artifactModules: List<String>,
        suffix: String,
        versions: List<String>,
        uniqueName: String,
    ): List<Pair<String, File>> {
        val m2Repo = File(System.getProperty("user.home"), ".m2/repository")
        val m2GroupDir = File(m2Repo, group.replace('.', '/'))
        val m2ArtifactDirs = artifactModules.flatMap { artifactModule ->
            listOf(File(m2GroupDir, "$artifactModule-$suffix"), File(m2GroupDir, artifactModule))
        }.distinct()
        val m2Versions = (versions + m2ArtifactDirs.flatMap { dir ->
            dir.listFiles()?.filter(File::isDirectory)?.map(File::getName).orEmpty()
        }).distinct()
        val matched = mutableListOf<Pair<String, File>>()
        val candidatePairs = m2Versions.asSequence().flatMap { version ->
            m2ArtifactDirs.asSequence()
                .map { File(it, version) }
                .filter(File::isDirectory)
                .flatMap { it.listFiles().orEmpty().asSequence() }
                .filter { it.isFile && it.extension == "klib" }
                .map { version to it }
        }
        for ((version, candidate) in candidatePairs) {
            if (runCatching { inspector.info(candidate) }.getOrNull()?.name == uniqueName) {
                matched += version to candidate
            }
        }
        return matched
    }

    /**
     * Exclude unreferenced Kotlin/Native distribution platform KLIBs (for example all ~180 Apple
     * SDK framework stubs on macOS/iOS). Any platform KLIB required by the host, host libraries,
     * or configured modules is pulled in transitively by [resolveFullGraph].
     */
    private fun filterInitialPaths(rawInitialPaths: List<File>): List<File> {
        val platformRoot = File(konanHome, "klib/platform/$target").canonicalFile.toPath()
        val result = linkedSetOf<File>()
        rawInitialPaths.forEach { path ->
            if (!path.toPath().startsWith(platformRoot)) {
                result += path
            }
        }
        modules.forEach { module ->
            inspector.info(module.klib).depends.forEach { dependency ->
                val platformPath = File(konanHome, "klib/platform/$target/$dependency")
                if (platformPath.exists()) {
                    result += platformPath.canonicalFile
                }
            }
        }
        return result.toList()
    }

    private fun resolveFullGraph(initialPaths: List<File>, moduleCache: File): ResolvedGraph {
        val graph = linkedMapOf<String, Klib>()
        val implementation = linkedSetOf<String>()
        val compatibility = linkedSetOf<String>()
        initialPaths.forEach { path ->
            val info = inspector.info(path)
            graph[info.name] = info
            implementation += info.name
        }

        while (true) {
            val missing = graph.values.flatMap { it.depends }.filterNot { it in graph }.distinct().sorted()
            if (missing.isEmpty()) break
            val evidence = resolvedVersionEvidence
            var added = false
            missing.forEach { name ->
                val info = resolveMissingKlib(name, graph, evidence, moduleCache, implementation, compatibility)
                    ?: return@forEach
                graph[info.name] = info
                added = true
            }
            if (!added) {
                val evidence = resolvedVersionEvidence
                val details = missing.joinToString("; ") { name ->
                    val versions = evidence[name].orEmpty().sortedWith(naturalVersionComparator).joinToString().ifEmpty { "none" }
                    "$name (Gradle versions: $versions)"
                }
                throw GradleException("Could not resolve KLIB dependencies after resolving the available graph: $details")
            }
        }
        log("resolved ${graph.size} KLIB identities (${implementation.size} implementation, ${compatibility.size} compatibility)")
        return ResolvedGraph(graph, implementation, compatibility)
    }

    private fun resolveMissingKlib(
        name: String,
        graph: Map<String, Klib>,
        evidence: Map<String, Set<String>>,
        moduleCache: File,
        implementation: MutableSet<String>,
        compatibility: MutableSet<String>,
    ): Klib? {
        val platformPath = File(konanHome, "klib/platform/$target/$name")
        if (platformPath.exists()) {
            return inspector.info(platformPath).also { implementation += it.name }
        }
        val parentName = cinteropParentUniqueName(name)
        val dependerVersions = graph.values.asSequence()
            .filter { name in it.depends }
            .mapNotNull { cachedMavenVersion(it.path) }
            .toSet()
        val resolutionEvidence = buildSet {
            addAll(evidence[name].orEmpty())
            if (parentName != null) {
                addAll(evidence[parentName].orEmpty())
                graph[parentName]?.path?.let(::cachedMavenVersion)?.let(::add)
            }
            addAll(dependerVersions)
        }
        val path = findMavenKlib(name, resolutionEvidence, moduleCache)
        if (path == null) {
            log(
                "deferring Native KLIB $name until more Gradle version evidence is available " +
                    "(${resolutionEvidence.sortedWith(naturalVersionComparator).joinToString().ifEmpty { "none" }})"
            )
            return null
        }
        return inspector.info(path).also { compatibility += it.name }
    }

    private fun topoOrder(graph: Map<String, Klib>): List<String> {
        val dependencies = graph.mapValues { (key, value) -> value.depends.toSet() - key }
        val left = graph.keys.toMutableSet()
        val order = mutableListOf<String>()
        while (left.isNotEmpty()) {
            val ready = left.filter { name -> dependencies.getValue(name).none { it in left } }.sorted()
            if (ready.isEmpty()) throw GradleException("Cycle in KLIB dependency graph: ${left.sorted()}")
            order += ready
            left.removeAll(ready.toSet())
        }
        return order
    }

    private fun transitiveDependencies(name: String, graph: Map<String, Klib>): Set<String> {
        val result = linkedSetOf<String>()
        val stack = ArrayDeque(graph.getValue(name).depends)
        while (stack.isNotEmpty()) {
            val dependency = stack.removeLast()
            if (dependency == name || dependency in result) continue
            val item = graph[dependency] ?: throw GradleException("Unknown dependency $dependency referenced by $name")
            result += dependency
            item.depends.forEach(stack::addLast)
        }
        return result
    }

    private fun prepareCacheRoot(resolved: ResolvedGraph, compilerCacheIdentity: String): Set<String> {
        workDirectory.mkdirs()
        val old = Properties().apply {
            if (graphFile.isFile) graphFile.inputStream().use(::load)
        }
        val oldCompilerCacheIdentity = old.getProperty("compilerCacheIdentity")
        val oldTarget = old.getProperty("target")
        if (
            staticCache.exists() &&
            (oldCompilerCacheIdentity != compilerCacheIdentity || oldTarget != target)
        ) {
            log("Kotlin/Native compiler/target changed; invalidating all static caches")
            staticCache.deleteRecursively()
            hybridCache.deleteRecursively()
        }
        val invalidated = linkedSetOf<String>()
        old.stringPropertyNames().filter { it.startsWith("library.") }.forEach { key ->
            val name = key.removePrefix("library.")
            val newPath = resolved.graph[name]?.path?.absolutePath
            if (newPath != old.getProperty(key)) {
                cacheDir(staticCache, name, target).deleteRecursively()
                invalidated += name
            }
        }
        val localHashes = linkedMapOf<String, String>()
        resolved.graph.toSortedMap().forEach { entry ->
            val name = entry.key
            val klib = entry.value
            if (!isLocalKlib(klib.path)) return@forEach
            val hash = sha256Path(klib.path)
            localHashes[name] = hash
            if (old.getProperty("localHash.$name") != hash) {
                cacheDir(staticCache, name, target).deleteRecursively()
                invalidated += name
            }
        }
        if (graphFile.isFile && invalidated.isNotEmpty()) {
            log("KLIB graph changed; preserving compatible caches and invalidating ${invalidated.size} identities")
        }
        staticCache.mkdirs()
        Properties().apply {
            setProperty("target", target)
            setProperty("compilerCacheIdentity", compilerCacheIdentity)
            for (entry in resolved.graph.toSortedMap().entries) {
                setProperty("library.${entry.key}", entry.value.path.absolutePath)
            }
            for (entry in localHashes.entries) {
                setProperty("localHash.${entry.key}", entry.value)
            }
            setProperty("implementation", resolved.implementation.sorted().joinToString("|"))
            setProperty("compatibility", resolved.compatibility.sorted().joinToString("|"))
            graphFile.outputStream().use { store(it, "Kotlin/Native runtime-loader cache graph") }
        }
        return invalidated
    }

    private fun isLocalKlib(path: File): Boolean = runCatching {
        path.canonicalFile.toPath().startsWith(rootDirectory.canonicalFile.toPath())
    }.getOrDefault(false)

    private fun isCompleteCacheIn(cacheRoot: File, name: String): Boolean {
        val directory = cacheDir(cacheRoot, name, target)
        return cacheArchive(cacheRoot, name, target) != null && listOf(
            "metadata.properties",
            "bin/bitcode_deps",
            "ir/class_fields",
            "ir/eager_init",
            "ir/inline_bodies",
            "ir/trivial_getters",
        ).all { relative -> File(directory, relative).isFile }
    }

    private fun buildHostCaches(
        graph: Map<String, Klib>,
        order: List<String>,
        invalidated: Set<String>,
    ) {
        val dirty = linkedSetOf<String>()
        val rank = order.withIndex().associate { it.value to it.index }
        order.forEachIndexed { index, name ->
            val item = graph.getValue(name)
            val shouldBuild = !isCompleteCacheIn(staticCache, name) ||
                name in invalidated ||
                item.depends.any { it in dirty }
            if (shouldBuild) {
                dirty += name
            } else {
                log("cache ${"%02d".format(index + 1)}/${order.size} reuse $name")
            }
        }
        if (dirty.isEmpty()) return

        val workers = staticCacheWorkerCount(dirty.size)
        if (workers > 1) {
            log("building ${dirty.size}/${order.size} static cache(s) with $workers parallel workers")
        }
        runParallelCacheDag(graph, order, rank, dirty, workers)
    }

    private fun runParallelCacheDag(
        graph: Map<String, Klib>,
        order: List<String>,
        rank: Map<String, Int>,
        dirty: Set<String>,
        workers: Int,
    ) {
        val remainingDeps = linkedMapOf<String, Int>()
        val dependents = linkedMapOf<String, MutableList<String>>()
        for (name in dirty) {
            val dirtyDeps = graph.getValue(name).depends.distinct().filter { it in dirty && it != name }
            remainingDeps[name] = dirtyDeps.size
            dirtyDeps.forEach { dep -> dependents.getOrPut(dep) { mutableListOf() }.add(name) }
        }

        val stagingRoot = File(workDirectory, "static-cache-staging").apply {
            deleteRecursively()
            mkdirs()
        }
        val executor = Executors.newFixedThreadPool(workers)
        val completion = ExecutorCompletionService<String>(executor)
        val logLock = Any()
        var inFlight = 0
        var firstFailure: Throwable? = null

        fun submitNode(name: String) {
            val index = rank.getValue(name)
            completion.submit {
                buildSingleHostCache(name, index, order.size, graph, rank, stagingRoot, logLock)
                name
            }
            inFlight++
        }

        try {
            dirty.filter { remainingDeps.getValue(it) == 0 }.forEach(::submitNode)
            while (inFlight > 0) {
                val future = completion.take()
                inFlight--
                val finished = try {
                    future.get()
                } catch (error: ExecutionException) {
                    if (firstFailure == null) firstFailure = error.cause ?: error
                    continue
                }
                if (firstFailure != null) continue
                for (dependent in dependents[finished].orEmpty()) {
                    val left = remainingDeps.getValue(dependent) - 1
                    remainingDeps[dependent] = left
                    if (left == 0) submitNode(dependent)
                }
            }
        } finally {
            executor.shutdownNow()
            stagingRoot.deleteRecursively()
        }
        firstFailure?.let { throw it }
    }

    private fun buildSingleHostCache(
        name: String,
        index: Int,
        total: Int,
        graph: Map<String, Klib>,
        rank: Map<String, Int>,
        stagingRoot: File,
        logLock: Any,
    ) {
        val item = graph.getValue(name)
        synchronized(logLock) {
            log("cache ${"%02d".format(index + 1)}/$total build $name")
        }
        val workerCacheRoot = File(stagingRoot, "cache-$index").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val command = buildHostCacheCommand(name, item, graph, rank, workerCacheRoot)
            val result = runCommand(command, capture = true)
            if (result.output.isNotBlank()) {
                synchronized(logLock) { print(result.output) }
            }
            if (!isCompleteCacheIn(workerCacheRoot, name)) {
                throw GradleException("Kotlin/Native produced an incomplete static cache for $name")
            }
            val builtDir = cacheDir(workerCacheRoot, name, target)
            val targetDir = cacheDir(staticCache, name, target)
            moveDirectory(builtDir, targetDir)
        } finally {
            workerCacheRoot.deleteRecursively()
        }
    }

    private fun buildHostCacheCommand(
        name: String,
        item: Klib,
        graph: Map<String, Klib>,
        rank: Map<String, Int>,
        cacheRoot: File,
    ): List<String> {
        val command = mutableListOf(
            konanc.absolutePath,
            "-target", target,
        )
        command += targetStaticCacheCompilerArgs(target)
        if (releaseMode) {
            command += "-Xbinary=smallBinary=true"
        } else {
            command += "-g"
        }
        command += listOf(
            "-produce", "static_cache",
            "-Xadd-cache=${item.path.absolutePath}",
            "-Xcache-directory=${cacheRoot.absolutePath}",
        )
        transitiveDependencies(name, graph).sortedBy { rank.getValue(it) }.forEach { dependency ->
            val dep = graph.getValue(dependency)
            val depCache = cacheDir(staticCache, dependency, target)
            if (!isCompleteCacheIn(staticCache, dependency)) {
                throw GradleException("Dependency cache is missing: $dependency")
            }
            command += listOf(
                "-library", dep.path.absolutePath,
                "-Xcached-library=${dep.path.absolutePath},${depCache.absolutePath}",
            )
        }
        return command
    }

    private fun buildModuleCache(
        input: ModuleBuildInput,
        graph: Map<String, Klib>,
        order: List<String>,
    ): CachedModule {
        val module = inspector.info(input.klib)
        cacheDir(staticCache, module.name, target).deleteRecursively()
        val command = mutableListOf(
            konanc.absolutePath,
            "-target", target,
        )
        command += targetStaticCacheCompilerArgs(target)
        if (releaseMode) {
            command += "-Xbinary=smallBinary=true"
        } else {
            command += "-g"
        }
        command += listOf(
            "-produce", "static_cache",
            "-Xadd-cache=${module.path.absolutePath}",
            "-Xcache-directory=${staticCache.absolutePath}",
        )
        order.forEach { name ->
            val item = graph.getValue(name)
            command += listOf(
                "-library", item.path.absolutePath,
                "-Xcached-library=${item.path.absolutePath},${cacheDir(staticCache, name, target).absolutePath}",
            )
        }
        log("building module '${module.name}' as a separately compiled Kotlin/Native cache")
        runCommand(command)
        val archive = cacheArchive(staticCache, module.name, target)
            ?: throw GradleException("Module static cache was not produced: ${module.name}")
        return CachedModule(input, module, archive)
    }

    private data class CachedModule(
        val input: ModuleBuildInput,
        val module: Klib,
        val archive: File,
    )

    private data class LinkedModule(
        val input: ModuleBuildInput,
        val module: Klib,
        val archive: File,
        val sharedLibrary: File,
    )
}

private fun moveDirectory(source: File, target: File) {
    target.deleteRecursively()
    if (!source.renameTo(target)) {
        source.copyRecursively(target, overwrite = true)
        source.deleteRecursively()
    }
}

internal fun staticCacheWorkerCount(
    dirtyCount: Int,
    availableProcessors: Int = Runtime.getRuntime().availableProcessors(),
): Int = when {
    dirtyCount <= 1 -> 1
    availableProcessors >= 6 -> minOf(4, dirtyCount)
    else -> minOf(availableProcessors.coerceIn(1, 3), dirtyCount)
}

internal fun readKlibManifest(canonical: File): Klib? = runCatching {
    val properties = Properties()
    if (canonical.isDirectory) {
        val manifest = File(canonical, "default/manifest")
        if (!manifest.isFile) return@runCatching null
        manifest.inputStream().buffered().use(properties::load)
    } else if (canonical.isFile) {
        ZipFile(canonical).use { zip ->
            val entry = zip.getEntry("default/manifest") ?: return@runCatching null
            zip.getInputStream(entry).buffered().use(properties::load)
        }
    } else {
        return@runCatching null
    }
    val name = properties.getProperty("unique_name")?.trim()?.takeIf { it.isNotEmpty() }
        ?: return@runCatching null
    val depends = properties.getProperty("depends")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.split(Regex("\\s+"))
        .orEmpty()
    Klib(name, canonical, depends)
}.getOrNull()

private val naturalVersionComparator = Comparator<String> { left, right ->
    val token = Regex("(\\d+)|([^\\d]+)")
    val a = token.findAll(left).map { it.value }.toList()
    val b = token.findAll(right).map { it.value }.toList()
    val count = maxOf(a.size, b.size)
    for (index in 0 until count) {
        val av = a.getOrNull(index) ?: return@Comparator -1
        val bv = b.getOrNull(index) ?: return@Comparator 1
        val an = av.toLongOrNull()
        val bn = bv.toLongOrNull()
        val comparison = if (an != null && bn != null) an.compareTo(bn) else av.lowercase().compareTo(bv.lowercase())
        if (comparison != 0) return@Comparator comparison
    }
    0
}
