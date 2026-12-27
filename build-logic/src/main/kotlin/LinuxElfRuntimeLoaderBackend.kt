package dev.brahmkshatriya.runtimeloader.gradle

import org.gradle.api.GradleException
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal class LinuxElfRuntimeLoaderBackend(
    override val target: String,
    private val konanHome: File,
) : NativeRuntimeLoaderBackend {
    init {
        require(target == "linux_x64" || target == "linux_arm64") {
            "Linux ELF backend does not support $target"
        }
    }
    override val sharedLibraryExtension: String = "so"

    override fun requireTools() {
        requireTool("nm")
        requireTool("ar")
        linuxToolchain()
    }

    override fun linkModule(
        module: Klib,
        moduleArchive: File,
        output: File,
        workDirectory: File,
        hostExecutable: File?,
        linkDirectories: List<File>,
        log: (String) -> Unit,
        releaseMode: Boolean,
    ): File {
        val toolchain = linuxToolchain()
        val clang = toolchain.clang.absolutePath
        output.parentFile.mkdirs()
        val safeId = output.nameWithoutExtension.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        val bootstrapSource = File(workDirectory, "module_bootstrap_$safeId.c")
        val objectFile = File(workDirectory, "module_bootstrap_$safeId.o")
        val initSymbol = "_Konan_init_${module.name}"
        exposeModuleSymbols(moduleArchive, log)
        bootstrapSource.writeText(
            """
            #include <pthread.h>

            extern void konan_module_init(void)
                __asm__("${cString(initSymbol)}");

            static pthread_once_t runtime_loader_once = PTHREAD_ONCE_INIT;

            static void runtime_loader_init_once(void) {
                konan_module_init();
            }

            __attribute__((visibility("default")))
            void runtime_loader_module_init(void) {
                pthread_once(&runtime_loader_once, runtime_loader_init_once);
            }
            """.trimIndent() + "\n"
        )
        log("generated ELF module-init bootstrap for ${module.name}")
        val optFlags = if (releaseMode) listOf("-O2") else listOf("-O0", "-g")
        runCommand(
            listOf(clang) + toolchain.compilerArgs + listOf("-fPIC") + optFlags + listOf(
                "-pthread", "-c",
                bootstrapSource.absolutePath, "-o", objectFile.absolutePath,
            )
        )
        output.delete()
        val linkOptFlags = if (releaseMode) listOf("-Wl,--icf=safe", "-Wl,-O2") else emptyList()
        runCommand(
            listOf(clang) + toolchain.compilerArgs + listOf(
                "-shared", "-o", output.absolutePath,
                objectFile.absolutePath,
                "-Wl,--whole-archive", moduleArchive.absolutePath,
                "-Wl,--no-whole-archive",
                "-Wl,--allow-shlib-undefined",
            ) + linkOptFlags + listOf(
                "-pthread",
                "-fuse-ld=${toolchain.linker.absolutePath}",
            )
        )
        if (releaseMode) {
            stripElf(output, "--strip-unneeded", log)
        }
        return output
    }

    private fun exposeModuleSymbols(archive: File, log: (String) -> Unit) {
        val ar = requireTool("ar")
        val temp = Files.createTempDirectory("runtime-loader-module-").toFile()
        try {
            val members = runCommand(listOf(ar, "t", archive.absolutePath), capture = true)
                .output.lineSequence().filter { it.isNotBlank() }.toList()
            runCommand(listOf(ar, "x", archive.absolutePath), cwd = temp)
            var exported = 0
            members.forEach { member ->
                val obj = File(temp, member)
                if (!obj.isFile) return@forEach
                val callableSymbols = rawDefinedFunctionSymbols(obj)
                if (callableSymbols.isEmpty()) return@forEach
                patchElfObjectSymbols(obj, makeDefault = callableSymbols, makeWeak = emptySet())
                exported += callableSymbols.size
            }
            archive.delete()
            archive.parentFile.mkdirs()
            runCommand(listOf(ar, "rcs", archive.absolutePath) + members, cwd = temp)
            log("exposed $exported module-defined symbols for application-level resolution")
        } finally {
            temp.deleteRecursively()
        }
    }

    override fun prepareHostCaches(
        resolved: ResolvedGraph,
        staticCache: File,
        hybridCache: File,
        moduleLibraries: List<File>,
        log: (String) -> Unit,
        exportPolicy: OpenWorldExportPolicy,
    ) {
        val ar = requireTool("ar")
        val openWorld = moduleLibraries.isEmpty()
        log(
            if (openWorld) "creating open-world Linux/ELF host cache view"
            else "creating Linux/ELF host cache view for ${moduleLibraries.size} module(s)"
        )
        hardlinkCopyTree(staticCache, hybridCache)

        val imports = if (openWorld) emptySet() else moduleLibraries.flatMapTo(linkedSetOf(), ::rawModuleImports)
        val implementationSymbols = resolved.implementation.flatMapTo(linkedSetOf()) { name ->
            cacheArchive(staticCache, name)?.let(::rawDefinedSymbols).orEmpty()
        }
        val exposed = linkedSetOf<String>()
        var weakened = 0
        var changedArchives = 0

        resolved.graph.keys.forEach { name ->
            val archive = cacheArchive(hybridCache, name) ?: return@forEach
            val temp = Files.createTempDirectory("runtime-loader-cache-").toFile()
            try {
                val members = runCommand(listOf(ar, "t", archive.absolutePath), capture = true)
                    .output.lineSequence().filter { it.isNotBlank() }.toList()
                runCommand(listOf(ar, "x", archive.absolutePath), cwd = temp)
                var archiveChanged = false
                members.forEach memberLoop@{ member ->
                    val obj = File(temp, member)
                    if (!obj.exists()) return@memberLoop
                    val defined = rawDefinedSymbols(obj)
                    val makeWeak = if (name in resolved.compatibility) {
                        (defined intersect implementationSymbols)
                            .filterNot { it.startsWith("_Konan_init_") }
                            .toSet()
                    } else emptySet()
                    val makeDefault = computeHostExportSymbols(
                        name = name,
                        openWorld = openWorld,
                        defined = defined,
                        makeWeak = makeWeak,
                        imports = imports,
                        exportPolicy = exportPolicy,
                    )
                    if (makeDefault.isEmpty() && makeWeak.isEmpty()) return@memberLoop

                    patchElfObjectSymbols(obj, makeDefault, makeWeak)
                    exposed += makeDefault
                    weakened += makeWeak.size
                    archiveChanged = true
                }
                if (archiveChanged) {
                    // Rebuild the archive inside the extraction directory first. GNU ar may
                    // create/rename temporary files beside its output, and rebuilding directly
                    // at the cache destination has proven unreliable when that path lives on a
                    // different filesystem or is backed by linked cache files.
                    val rebuilt = File(temp, "runtime-loader-rebuilt.a")
                    runCommand(listOf(ar, "rcs", rebuilt.absolutePath) + members, cwd = temp)
                    rebuilt.copyTo(archive, overwrite = true)
                    changedArchives++
                }
            } finally {
                temp.deleteRecursively()
            }
        }

        val systemImports = imports - exposed
        log(
            "ELF cache view: exported ${exposed.size} module symbols, weakened $weakened " +
                "compatibility definitions across $changedArchives archives"
        )
        if (systemImports.isNotEmpty()) {
            log("remaining module imports are supplied by libc/toolchain: ${systemImports.sorted().joinToString()}")
        }
    }

    override fun linkHost(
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
        releaseMode: Boolean,
    ): File {
        output.parentFile.mkdirs()
        val konanOutput = konanProgramOutputFile(output, ".kexe")
        output.delete()
        if (konanOutput != output) konanOutput.delete()
        val command = mutableListOf(konanc.absolutePath)
        if (releaseMode) {
            command += "-Xbinary=smallBinary=true"
        } else {
            command += listOf("-g", "-enable-assertions")
        }
        command += listOf(
            "-entry", entryPoint,
            "-nostdlib",
            "-no-default-libs",
            "-produce", "program",
            "-target", target,
            "-Xmulti-platform",
            "-Xpre-link-caches=disable",
            "-linker-option", "-Wl,--export-dynamic",
            "-linker-option", "-Wl,--as-needed",
            "-output", konanOutput.absolutePath,
        )
        if (target == "linux_arm64" || releaseMode) {
            command += listOf("-linker-option", "-Wl,--gc-sections")
        }
        if (releaseMode) {
            command += listOf(
                "-linker-option", "-Wl,--icf=safe",
                "-linker-option", "-Wl,-O2",
            )
        }
        linkDirectories.forEach { directory ->
            command += listOf("-linker-option", "-L${directory.absolutePath}")
        }
        linkerOptions.forEach { option -> command += listOf("-linker-option", option) }
        order.forEach { name ->
            val item = graph.getValue(name)
            val linkLibrary = sanitizedHostLibrary(hybridCache, item.path)
            command += listOf("-library", linkLibrary.absolutePath)
            if (cacheArchive(hybridCache, name) != null) {
                command += "-Xcached-library=${linkLibrary.absolutePath},${cacheDir(hybridCache, name).absolutePath}"
            }
        }
        log("linking Linux/ELF host executable with a process-visible Kotlin ABI")
        if (moduleLibraries.isEmpty()) {
            linkOpenWorldHost(command, hybridCache, log)
        } else {
            runCommand(command)
        }
        finalizeKonanProgramOutput(konanOutput, output)
        if (releaseMode) {
            stripElf(output, "--strip-all", log)
        }
        return output
    }

    private fun stripElf(binary: File, modeFlag: String, log: (String) -> Unit) {
        val stripTool = linuxToolchain().strip?.absolutePath
            ?: runCatching { requireTool("strip") }.getOrNull()
            ?: return
        val before = binary.length()
        runCommand(listOf(stripTool, modeFlag, binary.absolutePath))
        val after = binary.length()
        log("stripped ${binary.name} ($modeFlag): ${before / 1024} KiB -> ${after / 1024} KiB")
    }

    private fun linkOpenWorldHost(
        command: List<String>,
        hybridCache: File,
        log: (String) -> Unit,
    ) {
        val demoted = linkedSetOf<String>()
        repeat(4) { attempt ->
            val result = runCommand(command, capture = true, check = false)
            if (result.exitCode == 0) {
                if (result.output.isNotBlank()) print(result.output)
                return
            }
            val candidates = parseUnlinkedExportReferences(result.output, hybridCache)
                .mapValues { (_, symbols) -> symbols.filterTo(linkedSetOf()) { it !in demoted } }
                .filterValues { it.isNotEmpty() }
            if (candidates.isEmpty() || attempt == 3) {
                if (result.output.isNotBlank()) print(result.output)
                throw GradleException("Command failed (${result.exitCode}): ${command.joinToString(" ")}")
            }
            val demotedCount = demoteArchiveExports(candidates)
            candidates.values.forEach { demoted += it }
            if (demotedCount == 0) {
                if (result.output.isNotBlank()) print(result.output)
                throw GradleException("Command failed (${result.exitCode}): ${command.joinToString(" ")}")
            }
            val preview = candidates.values.flatten().take(5).joinToString()
            log("demoted $demotedCount open-world export(s) referencing unlinked native symbols: $preview")
        }
    }

    private fun parseUnlinkedExportReferences(
        linkerOutput: String,
        hybridCache: File,
    ): Map<File, MutableSet<String>> {
        val cacheRoot = hybridCache.canonicalFile.toPath()
        val pattern = Regex(""">>>\s+\S+:\((.+)\) in archive (.+)$""")
        val byArchive = linkedMapOf<File, MutableSet<String>>()
        for (line in linkerOutput.lineSequence()) {
            val match = pattern.find(line.trim()) ?: continue
            val symbol = match.groupValues[1].trim()
            val archive = File(match.groupValues[2].trim()).canonicalFile
            if (symbol.isEmpty() || !archive.isFile) continue
            if (!archive.toPath().startsWith(cacheRoot)) continue
            byArchive.getOrPut(archive) { linkedSetOf() }.add(symbol)
        }
        return byArchive
    }

    private fun demoteArchiveExports(candidates: Map<File, Set<String>>): Int {
        val ar = requireTool("ar")
        var totalChanged = 0
        for ((archive, symbols) in candidates) {
            totalChanged += demoteSingleArchiveExports(ar, archive, symbols)
        }
        return totalChanged
    }

    private fun demoteSingleArchiveExports(ar: String, archive: File, symbols: Set<String>): Int {
        val temp = Files.createTempDirectory("runtime-loader-demote-").toFile()
        try {
            val members = runCommand(listOf(ar, "t", archive.absolutePath), capture = true)
                .output.lineSequence().filter { it.isNotBlank() }.toList()
            runCommand(listOf(ar, "x", archive.absolutePath), cwd = temp)
            var changedCount = 0
            for (member in members) {
                val obj = File(temp, member)
                if (!obj.isFile) continue
                val closure = expandReverseCallerClosure(obj, symbols)
                if (patchElfObjectSymbols(obj, emptySet(), emptySet(), makeHidden = closure)) {
                    changedCount += closure.size
                }
            }
            if (changedCount > 0) {
                val rebuilt = File(temp, "runtime-loader-rebuilt.a")
                runCommand(listOf(ar, "rcs", rebuilt.absolutePath) + members, cwd = temp)
                rebuilt.copyTo(archive, overwrite = true)
            }
            return changedCount
        } finally {
            temp.deleteRecursively()
        }
    }

    private fun expandReverseCallerClosure(objectFile: File, seeds: Set<String>): Set<String> {
        val readelf = runCatching { requireTool("readelf") }.getOrNull() ?: return seeds
        val result = runCommand(listOf(readelf, "-rW", objectFile.absolutePath), capture = true, check = false)
        if (result.exitCode != 0) return seeds
        val callersByTarget = parseRelocationCallers(result.output)
        val closure = linkedSetOf<String>()
        val queue = ArrayDeque<String>()
        for (seed in seeds) {
            if (closure.add(seed)) queue.addLast(seed)
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (caller in callersByTarget[current].orEmpty()) {
                if (closure.add(caller)) queue.addLast(caller)
            }
        }
        return closure
    }

    private fun parseRelocationCallers(readelfOutput: String): Map<String, MutableSet<String>> {
        val headerRegex = Regex("""Relocation section '\.rela\.(?:text|rodata|data\.rel\.ro)\.(.+)'""")
        val callers = hashMapOf<String, MutableSet<String>>()
        var currentCaller: String? = null
        for (line in readelfOutput.lineSequence()) {
            if (line.startsWith("Relocation section ")) {
                currentCaller = headerRegex.find(line)?.groupValues?.get(1)
                continue
            }
            val caller = currentCaller ?: continue
            val parts = line.trim().split(Regex("\\s+"), limit = 6)
            if (parts.size < 5) continue
            val target = stripSectionPrefix(parts[4])
            if (target.isNotEmpty()) {
                callers.getOrPut(target) { linkedSetOf() }.add(caller)
            }
        }
        return callers
    }

    private fun stripSectionPrefix(symbolOrSection: String): String = when {
        symbolOrSection.startsWith(".text.") -> symbolOrSection.removePrefix(".text.")
        symbolOrSection.startsWith(".rodata.") -> symbolOrSection.removePrefix(".rodata.")
        symbolOrSection.startsWith(".data.rel.ro.") -> symbolOrSection.removePrefix(".data.rel.ro.")
        else -> symbolOrSection
    }

    /**
     * Some native cinterop KLIBs (such as Compose Native's SDL3 interop) pass `--exclude-libs=ALL`
     * in their KLIB manifest `linkerOpts`, which suppresses exporting symbols from all static
     * archives — including every Kotlin/Native static cache `.a` archive — breaking `-Wl,--export-dynamic`.
     * Strip `--exclude-libs=ALL` in a private manifest-only copy under `hybridCache` without mutating
     * Gradle/Maven caches.
     */
    private fun sanitizedHostLibrary(hybridCache: File, source: File): File {
        if (!source.isFile || !source.name.endsWith(".klib")) return source
        val originalManifest = runCatching {
            ZipFile(source).use { zip ->
                val entry = zip.getEntry("default/manifest") ?: return source
                zip.getInputStream(entry).readBytes().decodeToString()
            }
        }.getOrNull() ?: return source
        if ("--exclude-libs" !in originalManifest) return source

        val destDir = File(hybridCache, "runtime-loader-klibs").apply { mkdirs() }
        val destination = File(destDir, source.name)
        val sourceStamp = "${source.length()}:${source.lastModified()}"
        val stampFile = File(destDir, "${source.name}.stamp")
        if (destination.isFile && stampFile.isFile && stampFile.readText() == sourceStamp) {
            return destination
        }

        val tempFile = File(destDir, "${source.name}.tmp").apply { delete() }
        copyKlibWithoutExcludeLibs(source, tempFile)
        destination.delete()
        if (!tempFile.renameTo(destination)) {
            tempFile.copyTo(destination, overwrite = true)
            tempFile.delete()
        }
        stampFile.writeText(sourceStamp)
        return destination
    }

    private fun copyKlibWithoutExcludeLibs(source: File, tempFile: File) {
        ZipFile(source).use { input ->
            ZipOutputStream(tempFile.outputStream().buffered()).use { output ->
                val entries = input.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    output.putNextEntry(ZipEntry(entry.name).apply { time = entry.time })
                    val bytes = input.getInputStream(entry).use { it.readBytes() }
                    val written = if (entry.name == "default/manifest") stripExcludeLibs(bytes) else bytes
                    output.write(written)
                    output.closeEntry()
                }
            }
        }
    }

    private fun stripExcludeLibs(bytes: ByteArray): ByteArray = bytes.decodeToString()
        .replace("--exclude-libs\\=ALL", "")
        .replace("--exclude-libs=ALL", "")
        .replace("-Wl,--exclude-libs,ALL", "")
        .encodeToByteArray()

    private fun computeHostExportSymbols(
        name: String,
        openWorld: Boolean,
        defined: Set<String>,
        makeWeak: Set<String>,
        imports: Set<String>,
        exportPolicy: OpenWorldExportPolicy,
    ): Set<String> = when {
        openWorld && (isNativeInteropCache(name) || !exportPolicy.includesLibrary(name)) -> emptySet()
        openWorld -> defined.filterNotTo(linkedSetOf()) {
            it.startsWith("_Konan_init_") || it in makeWeak || !exportPolicy.includesSymbol(name, it)
        }
        else -> (defined intersect imports).toSet()
    }

    private fun isNativeInteropCache(name: String): Boolean =
        name.startsWith("org.jetbrains.kotlin.native.platform.") || "-cinterop-" in name

    private fun rawDefinedFunctionSymbols(objectFile: File): Set<String> {
        val output = runCommand(
            listOf(requireTool("nm"), "-g", "--defined-only", objectFile.absolutePath),
            capture = true,
        ).output
        return output.lineSequence().mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"), limit = 3)
            if (parts.size == 3 && parts[1] in setOf("T", "W")) parts[2] else null
        }.toSet()
    }

    private fun rawDefinedSymbols(archiveOrObject: File): Set<String> {
        val output = runCommand(
            listOf(requireTool("nm"), "-g", "--defined-only", archiveOrObject.absolutePath),
            capture = true,
        ).output
        return output.lineSequence().mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"), limit = 3)
            if (parts.size == 3) parts[2] else null
        }.toSet()
    }

    private fun rawModuleImports(sharedLibrary: File): Set<String> {
        val output = runCommand(
            listOf(requireTool("nm"), "-D", "-u", sharedLibrary.absolutePath),
            capture = true,
        ).output
        return output.lineSequence().mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size >= 2 && parts[parts.size - 2] in setOf("U", "w")) {
                parts.last().substringBefore('@')
            } else null
        }.toSet()
    }

    /**
     * Patch ELF64 symbol visibility/binding directly so Runtime Loader is not coupled to a
     * particular host llvm-objcopy version. Kotlin/Native Linux x64/arm64 cache objects are
     * little-endian ELF64 relocatables. st_other's low two bits encode visibility, while the high
     * nibble of st_info encodes GLOBAL/WEAK binding.
     */
    private fun patchElfObjectSymbols(
        objectFile: File,
        makeDefault: Set<String>,
        makeWeak: Set<String>,
        makeHidden: Set<String> = emptySet(),
    ): Boolean {
        if (makeDefault.isEmpty() && makeWeak.isEmpty() && makeHidden.isEmpty()) return false
        val bytes = objectFile.readBytes()
        if (bytes.size < ELF64_HEADER_SIZE ||
            bytes[0] != 0x7f.toByte() || bytes[1] != 'E'.code.toByte() ||
            bytes[2] != 'L'.code.toByte() || bytes[3] != 'F'.code.toByte() ||
            bytes[ELF_EI_CLASS].toInt() != ELFCLASS64 ||
            bytes[ELF_EI_DATA].toInt() != ELFDATA2LSB
        ) {
            throw GradleException("Expected a little-endian ELF64 cache object: $objectFile")
        }

        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val sectionOffset = buffer.getLong(ELF64_E_SHOFF).checkedOffset("section table", objectFile)
        val sectionEntrySize = buffer.getShort(ELF64_E_SHENTSIZE).toInt() and 0xffff
        var sectionCount = buffer.getShort(ELF64_E_SHNUM).toInt() and 0xffff
        if (sectionEntrySize < ELF64_SECTION_HEADER_SIZE || sectionOffset + sectionEntrySize > bytes.size) {
            throw GradleException("Invalid ELF64 section table in $objectFile")
        }
        if (sectionCount == 0) {
            val extendedCount = buffer.getLong(sectionOffset + ELF64_SH_SIZE)
            if (extendedCount <= 0 || extendedCount > Int.MAX_VALUE) {
                throw GradleException("Invalid extended ELF64 section count in $objectFile")
            }
            sectionCount = extendedCount.toInt()
        }
        if (sectionOffset.toLong() + sectionCount.toLong() * sectionEntrySize > bytes.size.toLong()) {
            throw GradleException("ELF64 section table exceeds file bounds: $objectFile")
        }

        var changed = false
        repeat(sectionCount) { sectionIndex ->
            val section = sectionOffset + sectionIndex * sectionEntrySize
            val type = buffer.getInt(section + ELF64_SH_TYPE)
            if (type != SHT_SYMTAB && type != SHT_DYNSYM) return@repeat

            val symbolsOffset = buffer.getLong(section + ELF64_SH_OFFSET).checkedOffset("symbol table", objectFile)
            val symbolsSize = buffer.getLong(section + ELF64_SH_SIZE)
            val symbolEntrySize = buffer.getLong(section + ELF64_SH_ENTSIZE)
            val stringTableIndex = buffer.getInt(section + ELF64_SH_LINK).toLong() and 0xffffffffL
            if (symbolsSize < 0 || symbolEntrySize < ELF64_SYMBOL_SIZE || stringTableIndex >= sectionCount) {
                throw GradleException("Invalid ELF64 symbol table in $objectFile")
            }
            if (symbolsOffset.toLong() + symbolsSize > bytes.size.toLong()) {
                throw GradleException("ELF64 symbol table exceeds file bounds: $objectFile")
            }

            val stringsSection = sectionOffset + stringTableIndex.toInt() * sectionEntrySize
            val stringsOffset = buffer.getLong(stringsSection + ELF64_SH_OFFSET).checkedOffset("string table", objectFile)
            val stringsSize = buffer.getLong(stringsSection + ELF64_SH_SIZE)
            if (stringsSize < 0 || stringsOffset.toLong() + stringsSize > bytes.size.toLong()) {
                throw GradleException("ELF64 string table exceeds file bounds: $objectFile")
            }

            val symbolCount = symbolsSize / symbolEntrySize
            if (symbolCount > Int.MAX_VALUE) {
                throw GradleException("ELF64 symbol table is too large: $objectFile")
            }
            repeat(symbolCount.toInt()) symbolLoop@{ symbolIndex ->
                val symbolOffset = symbolsOffset + (symbolIndex * symbolEntrySize).toInt()
                val stringIndex = buffer.getInt(symbolOffset + ELF64_ST_NAME).toLong() and 0xffffffffL
                if (stringIndex !in 1 until stringsSize) return@symbolLoop
                val name = elfString(bytes, stringsOffset + stringIndex.toInt(), stringsOffset + stringsSize.toInt())
                if (name.isEmpty()) return@symbolLoop

                if (name in makeDefault) {
                    val otherOffset = symbolOffset + ELF64_ST_OTHER
                    val other = bytes[otherOffset].toInt() and 0xff
                    val updated = other and ELF_ST_VISIBILITY_MASK.inv()
                    if (updated != other) {
                        bytes[otherOffset] = updated.toByte()
                        changed = true
                    }
                }
                if (name in makeHidden) {
                    val otherOffset = symbolOffset + ELF64_ST_OTHER
                    val other = bytes[otherOffset].toInt() and 0xff
                    val updated = (other and ELF_ST_VISIBILITY_MASK.inv()) or STV_HIDDEN
                    if (updated != other) {
                        bytes[otherOffset] = updated.toByte()
                        changed = true
                    }
                }
                if (name in makeWeak) {
                    val infoOffset = symbolOffset + ELF64_ST_INFO
                    val info = bytes[infoOffset].toInt() and 0xff
                    if ((info ushr 4) == STB_GLOBAL) {
                        bytes[infoOffset] = ((STB_WEAK shl 4) or (info and 0x0f)).toByte()
                        changed = true
                    }
                }
            }
        }
        if (changed) objectFile.writeBytes(bytes)
        return changed
    }

    private fun Long.checkedOffset(label: String, objectFile: File): Int {
        if (this < 0 || this > Int.MAX_VALUE) {
            throw GradleException("Invalid ELF64 $label offset in $objectFile")
        }
        return toInt()
    }

    private fun elfString(bytes: ByteArray, start: Int, limit: Int): String {
        var end = start
        while (end < limit && bytes[end].toInt() != 0) end++
        return if (end > start) String(bytes, start, end - start, Charsets.UTF_8) else ""
    }

    private data class LinuxToolchain(
        val clang: File,
        val linker: File,
        val strip: File?,
        val compilerArgs: List<String>,
    )

    private fun linuxToolchain(): LinuxToolchain {
        val properties = Properties().apply {
            File(konanHome, "konan/konan.properties").inputStream().use(::load)
        }
        val llvmName = properties.getProperty("llvm.linux_x64.user")
            ?: throw GradleException("Kotlin/Native LLVM dependency is missing for the Linux host")
        val gccName = properties.getProperty("toolchainDependency.$target")
            ?: throw GradleException("Kotlin/Native GCC toolchain dependency is missing for $target")
        val triple = properties.getProperty("targetTriple.$target")
            ?: throw GradleException("Kotlin/Native target triple is missing for $target")
        val dependencies = File(konanHome.parentFile, "dependencies")
        val llvm = File(dependencies, llvmName)
        val gcc = File(dependencies, gccName)
        val clang = File(llvm, "bin/clang")
        val linker = File(llvm, "bin/ld.lld")
        val sysroot = File(gcc, "$triple/sysroot")
        if (!clang.isFile || !linker.isFile || !sysroot.isDirectory) {
            throw GradleException(
                "Kotlin/Native Linux cross-toolchain is incomplete for $target. " +
                    "Expected $clang, $linker, and $sysroot. Compile the target once so Kotlin/Native downloads its dependencies."
            )
        }
        val strip = File(gcc, "$triple/bin/strip").takeIf(File::isFile)
        return LinuxToolchain(
            clang = clang,
            linker = linker,
            strip = strip,
            compilerArgs = listOf(
                "--target=$triple",
                "--sysroot=${sysroot.absolutePath}",
                "--gcc-toolchain=${gcc.absolutePath}",
            ),
        )
    }

    private fun cString(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun hardlinkCopyTree(source: File, destination: File) {
        destination.deleteRecursively()
        source.walkTopDown().forEach { item ->
            val relative = item.relativeTo(source)
            val targetFile = File(destination, relative.path)
            if (item.isDirectory) {
                targetFile.mkdirs()
            } else {
                targetFile.parentFile.mkdirs()
                runCatching { Files.createLink(targetFile.toPath(), item.toPath()) }
                    .recoverCatching {
                        Files.copy(
                            item.toPath(), targetFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.COPY_ATTRIBUTES,
                        )
                    }
                    .getOrThrow()
            }
        }
    }

    private companion object {
        const val ELF_EI_CLASS = 4
        const val ELF_EI_DATA = 5
        const val ELFCLASS64 = 2
        const val ELFDATA2LSB = 1
        const val ELF64_HEADER_SIZE = 64
        const val ELF64_SECTION_HEADER_SIZE = 64
        const val ELF64_SYMBOL_SIZE = 24L
        const val ELF64_E_SHOFF = 40
        const val ELF64_E_SHENTSIZE = 58
        const val ELF64_E_SHNUM = 60
        const val ELF64_SH_TYPE = 4
        const val ELF64_SH_OFFSET = 24
        const val ELF64_SH_SIZE = 32
        const val ELF64_SH_LINK = 40
        const val ELF64_SH_ENTSIZE = 56
        const val ELF64_ST_NAME = 0
        const val ELF64_ST_INFO = 4
        const val ELF64_ST_OTHER = 5
        const val SHT_SYMTAB = 2
        const val SHT_DYNSYM = 11
        const val STB_GLOBAL = 1
        const val STB_WEAK = 2
        const val STV_HIDDEN = 2
        const val ELF_ST_VISIBILITY_MASK = 0x03
    }
}
