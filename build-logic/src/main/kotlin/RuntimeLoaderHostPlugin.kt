package dev.brahmkshatriya.runtimeloader.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.artifacts.component.ModuleComponentSelector
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.Delete
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.bundling.Jar
import org.gradle.process.CommandLineArgumentProvider
import org.jetbrains.kotlin.gradle.tasks.KotlinNativeCompile

class RuntimeLoaderHostPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.requireRuntimeLoaderToolchain()
        project.configureNativeDependencyCompatibility()
        val extension = project.extensions.create("runtimeLoaderHost", RuntimeLoaderHostExtension::class.java)
        val buildAll = project.tasks.register("runtimeLoaderNativeBuild", DefaultTask::class.java) {
            group = "runtime loader"
            description = "Build Runtime Loader for the explicitly selected or current inferred Native target(s)."
        }
        val buildEveryTarget = project.tasks.register("runtimeLoaderNativeBuildAllTargets", DefaultTask::class.java) {
            group = "runtime loader"
            description = "Build Runtime Loader for every Native target configured in this host project."
        }
        val smokeAll = project.tasks.register("runtimeLoaderNativeSmoke", DefaultTask::class.java) {
            group = "verification"
            description = "Run shared-state smoke tests for every module registered against this host."
        }
        val verifyAll = project.tasks.register("runtimeLoaderNativeVerify", DefaultTask::class.java) {
            group = "verification"
            description = "Run the full runtime-loader integration suite for every module registered against this host."
        }
        val integrationAll = project.tasks.register("runtimeLoaderNativeIntegrationTest", DefaultTask::class.java) {
            group = "verification"
            description = "Verify Native typed loading, ABI rejection, shared state, and optional Compose integration."
        }
        val jvmIntegrationAll = project.tasks.register("runtimeLoaderJvmIntegrationTest", DefaultTask::class.java) {
            group = "verification"
            description = "Verify JVM module loading, host type identity, and shared state."
        }
        val wasmIntegrationAll = project.tasks.register("runtimeLoaderWasmJsIntegrationTest", DefaultTask::class.java) {
            group = "verification"
            description = "Verify WasmJs open-world dynamic module loading and shared host state."
        }
        val wasmBrowserDistributionAll = project.tasks.register("runtimeLoaderWasmJsBrowserDistribution", DefaultTask::class.java) {
            group = "distribution"
            description = "Build open-world WasmJs browser distributions with separately compiled modules."
        }
        val androidArtifacts = project.tasks.register("runtimeLoaderAndroidArtifacts", DefaultTask::class.java) {
            group = "verification"
            description = "Build Android DexClassLoader module artifacts for this host."
        }
        val check = project.tasks.findByName("check")?.let { project.tasks.named("check") }
            ?: project.tasks.register("check", DefaultTask::class.java) {
                group = "verification"
                description = "Run runtime-loader verification for this host."
            }
        val runAlias = project.tasks.register("runtimeLoaderNativeRun", DefaultTask::class.java) {
            group = "runtime loader"
            description = "Run the open-world host or the registered module when exactly one runnable target applies."
        }
        project.tasks.register("runtimeLoaderNativeClean", Delete::class.java) {
            group = "runtime loader"
            description = "Remove generated runtime-loader caches and linked native artifacts for this host."
            delete(project.layout.buildDirectory.dir("runtime-loader"))
        }

        project.gradle.projectsEvaluated {
            val specs = project.runtimeLoaderBuildRegistry().modulesForHost(project.path)
            if (specs.isEmpty() && !extension.openWorld.get()) {
                throw GradleException(
                    "No runtime-loader modules target ${project.path}. " +
                        "Apply dev.brahmkshatriya.runtime-loader.module to a module project and add this shell to runtimeLoaderModule.hosts, " +
                        "or set runtimeLoaderHost { openWorld.set(true) } to build a standalone open-world host."
                )
            }
            specs.groupBy { it.id }.filterValues { it.size > 1 }.keys.firstOrNull()?.let { duplicate ->
                throw GradleException("Multiple runtime-loader modules targeting ${project.path} use moduleId '$duplicate'")
            }
            specs.groupBy { it.outputFileName }.filterValues { it.size > 1 }.keys.firstOrNull()?.let { duplicate ->
                throw GradleException("Multiple runtime-loader modules targeting ${project.path} use output '$duplicate'")
            }

            specs.forEach { spec ->
                val moduleProject = project.rootProject.project(spec.moduleProjectPath)
                moduleProject.tasks.findByName("runtimeLoaderAndroidDex")?.let { androidDex ->
                    androidArtifacts.configure { dependsOn(androidDex) }
                }
            }

            configureJvmIntegration(project, extension, specs, jvmIntegrationAll, check)
            configureWasmJsTasks(project, extension, specs, wasmIntegrationAll, wasmBrowserDistributionAll, check)
            configureNativeTargets(
                project = project,
                extension = extension,
                specs = specs,
                tasks = NativeHostTasks(buildAll, buildEveryTarget, smokeAll, verifyAll, integrationAll, check, runAlias),
            )
        }
    }

    private data class NativeHostTasks(
        val buildAll: TaskProvider<DefaultTask>,
        val buildEveryTarget: TaskProvider<DefaultTask>,
        val smokeAll: TaskProvider<DefaultTask>,
        val verifyAll: TaskProvider<DefaultTask>,
        val integrationAll: TaskProvider<DefaultTask>,
        val check: TaskProvider<out Task>,
        val runAlias: TaskProvider<DefaultTask>,
    )

    private fun configureJvmIntegration(
        project: Project,
        extension: RuntimeLoaderHostExtension,
        specs: List<RegisteredRuntimeLoaderModule>,
        jvmIntegrationAll: TaskProvider<DefaultTask>,
        check: TaskProvider<out Task>,
    ) {
        val hostJvmJar = project.tasks.findByName("jvmJar")
            ?.let { project.tasks.named("jvmJar", Jar::class.java) }
        val jvmRuntimeClasspath = project.configurations.findByName("jvmRuntimeClasspath")
        if (hostJvmJar == null || jvmRuntimeClasspath == null || !extension.jvmMainClass.isPresent) return

        specs.forEach { spec ->
            val suffix = spec.id.toTaskSuffix()
            val moduleProject = project.rootProject.project(spec.moduleProjectPath)
            val moduleJvmJar = moduleProject.tasks.named("jvmJar", Jar::class.java)
            val jvmTest = registerJvmExecTask(
                project = project,
                taskName = "runtimeLoader${suffix}JvmIntegrationTest",
                taskDescription = "Run JVM integration checks for runtime-loader module '${spec.id}'.",
                extension = extension,
                hostJvmJar = hostJvmJar,
                moduleJvmJar = moduleJvmJar,
                jvmRuntimeClasspath = jvmRuntimeClasspath,
                flag = "--smoke",
            )
            jvmIntegrationAll.configure { dependsOn(jvmTest) }
            check.configure { dependsOn(jvmIntegrationAll) }

            if (spec.verifyCompose) {
                val jvmComposeTest = registerJvmExecTask(
                    project = project,
                    taskName = "runtimeLoader${suffix}JvmComposeIntegrationTest",
                    taskDescription = "Run JVM Compose integration checks for runtime-loader module '${spec.id}'.",
                    extension = extension,
                    hostJvmJar = hostJvmJar,
                    moduleJvmJar = moduleJvmJar,
                    jvmRuntimeClasspath = jvmRuntimeClasspath,
                    flag = "--verify-compose",
                )
                jvmIntegrationAll.configure { dependsOn(jvmComposeTest) }
            }
        }
    }

    private fun registerJvmExecTask(
        project: Project,
        taskName: String,
        taskDescription: String,
        extension: RuntimeLoaderHostExtension,
        hostJvmJar: TaskProvider<Jar>,
        moduleJvmJar: TaskProvider<Jar>,
        jvmRuntimeClasspath: Any,
        flag: String,
    ): TaskProvider<JavaExec> = project.tasks.register(taskName, JavaExec::class.java) {
        group = "verification"
        description = taskDescription
        dependsOn(hostJvmJar, moduleJvmJar)
        mainClass.set(extension.jvmMainClass)
        classpath(project.files(hostJvmJar.flatMap { it.archiveFile }, jvmRuntimeClasspath))
        argumentProviders.add(CommandLineArgumentProvider {
            listOf(
                moduleJvmJar.get().archiveFile.get().asFile.absolutePath,
                flag,
            )
        })
    }

    private fun configureWasmJsTasks(
        project: Project,
        extension: RuntimeLoaderHostExtension,
        specs: List<RegisteredRuntimeLoaderModule>,
        wasmIntegrationAll: TaskProvider<DefaultTask>,
        wasmBrowserDistributionAll: TaskProvider<DefaultTask>,
        check: TaskProvider<out Task>,
    ) {
        val hostWasmSync = project.tasks.findByName("wasmJsDevelopmentExecutableCompileSync")
        if (hostWasmSync == null || !extension.wasmModuleRunner.isPresent) return

        val wasmNpmInstall = project.rootProject.tasks.findByName("kotlinWasmNpmInstall")
            ?: throw GradleException(
                "WasmJs host ${project.path} requires the root kotlinWasmNpmInstall task"
            )
        val hostModuleName = project.rootProject.name + project.path.replace(':', '-')
        specs.forEach { spec ->
            val suffix = spec.id.toTaskSuffix()
            val moduleProject = project.rootProject.project(spec.moduleProjectPath)
            val moduleWasmSync = moduleProject.tasks.findByName("wasmJsDevelopmentExecutableCompileSync")
                ?: return@forEach
            val moduleName = project.rootProject.name + moduleProject.path.replace(':', '-')
            val hostPackageDir = project.rootProject.layout.buildDirectory.dir(
                "wasm/packages/$hostModuleName/kotlin"
            )
            val moduleSyncDir = moduleProject.layout.buildDirectory.dir(
                "compileSync/wasmJs/main/developmentExecutable/kotlin"
            )
            val wasmTest = project.tasks.register(
                "runtimeLoader${suffix}WasmJsIntegrationTest",
                WasmJsIntegrationTestTask::class.java,
            ) {
                group = "verification"
                description = "Run WasmJs integration checks for runtime-loader module '${spec.id}'."
                dependsOn(hostWasmSync, moduleWasmSync)
                hostPackageDirectory.set(hostPackageDir)
                moduleSyncDirectory.set(moduleSyncDir)
                this.hostModuleName.set(hostModuleName)
                this.moduleName.set(moduleName)
                runnerExport.set(extension.wasmModuleRunner)
            }
            wasmIntegrationAll.configure { dependsOn(wasmTest) }
            check.configure { dependsOn(wasmIntegrationAll) }

            val browserDistribution = project.tasks.register(
                "runtimeLoader${suffix}WasmJsBrowserDistribution",
                WasmJsBrowserDistributionTask::class.java,
            ) {
                group = "distribution"
                description = "Build a browser distribution for runtime-loader module '${spec.id}'."
                dependsOn(hostWasmSync, moduleWasmSync, wasmNpmInstall)
                hostPackageDirectory.set(hostPackageDir)
                moduleSyncDirectory.set(moduleSyncDir)
                outputDirectory.set(
                    project.layout.buildDirectory.dir("runtime-loader/wasmJs/browser/${spec.id}")
                )
                this.hostModuleName.set(hostModuleName)
                this.moduleName.set(moduleName)
            }
            wasmBrowserDistributionAll.configure { dependsOn(browserDistribution) }
            wasmIntegrationAll.configure { dependsOn(browserDistribution) }
        }
    }

    private fun configureNativeTargets(
        project: Project,
        extension: RuntimeLoaderHostExtension,
        specs: List<RegisteredRuntimeLoaderModule>,
        tasks: NativeHostTasks,
    ) {
        val legacyTarget = extension.target.orNull?.takeIf(String::isNotBlank)
        val declaredTargets = extension.targets.orNull.orEmpty().filter(String::isNotBlank).distinct()
        if (legacyTarget != null && declaredTargets.isNotEmpty()) {
            throw GradleException(
                "runtimeLoaderHost.target and runtimeLoaderHost.targets are mutually exclusive; " +
                    "use target for a legacy single-target host or targets/inference for a multi-target host."
            )
        }

        val supportedTargets = listOf(
            "linuxX64",
            "linuxArm64",
            "mingwX64",
            "macosX64",
            "macosArm64",
            "iosArm64",
        )
        val inferredTargets = supportedTargets.filter { target ->
            project.tasks.findByName("compileKotlin${target.replaceFirstChar { it.uppercase() }}") is KotlinNativeCompile
        }
        val targetNames = when {
            legacyTarget != null -> listOf(legacyTarget)
            declaredTargets.isNotEmpty() -> declaredTargets
            else -> inferredTargets
        }
        if (targetNames.isEmpty()) {
            tasks.buildAll.configure { enabled = false }
            tasks.buildEveryTarget.configure { enabled = false }
            tasks.smokeAll.configure { enabled = false }
            tasks.verifyAll.configure { enabled = false }
            tasks.integrationAll.configure { enabled = false }
            tasks.runAlias.configure { enabled = false }
            return
        }
        val unsupported = targetNames.filterNot { it in supportedTargets }
        if (unsupported.isNotEmpty()) {
            throw GradleException(
                "Unsupported Kotlin/Native Runtime Loader host target(s) $unsupported. " +
                    "Supported hosts are ${supportedTargets.joinToString()}."
            )
        }
        if (!extension.entryPoint.isPresent) {
            throw GradleException("runtimeLoaderHost.entryPoint is required for Native Runtime Loader hosts")
        }

        val currentTargets = targetNames.filter(::isCurrentNativeHostTarget)
        if (targetNames.any { it.startsWith("linux") }) {
            project.tasks.register("runtimeLoaderLinuxIntegrationTest", DefaultTask::class.java) {
                group = "verification"
                description = "Compatibility alias for runtimeLoaderNativeIntegrationTest on Linux hosts."
                dependsOn(tasks.integrationAll)
            }
        }

        val currentRunTasks = mutableListOf<Any>()
        targetNames.forEach { targetName ->
            configureNativeTarget(
                project = project,
                extension = extension,
                specs = specs,
                tasks = tasks,
                targetName = targetName,
                legacyTarget = legacyTarget,
                declaredTargets = declaredTargets,
                currentRunTasks = currentRunTasks,
            )
        }

        configureRunAlias(tasks, specs, currentTargets, currentRunTasks)
    }

    private fun configureNativeTarget(
        project: Project,
        extension: RuntimeLoaderHostExtension,
        specs: List<RegisteredRuntimeLoaderModule>,
        tasks: NativeHostTasks,
        targetName: String,
        legacyTarget: String?,
        declaredTargets: List<String>,
        currentRunTasks: MutableList<Any>,
    ) {
        val targetSuffix = targetName.replaceFirstChar { it.uppercase() }
        val compileTaskName = "compileKotlin$targetSuffix"
        if (project.tasks.findByName(compileTaskName) !is KotlinNativeCompile) {
            throw GradleException(
                "Runtime Loader target '$targetName' was configured for ${project.path}, " +
                    "but task '$compileTaskName' does not exist. Add that Kotlin/Native target or remove it from runtimeLoaderHost.targets."
            )
        }
        val hostCompile = project.tasks.named(compileTaskName, KotlinNativeCompile::class.java)
        val moduleCompiles = specs.associateWith { spec ->
            val moduleProject = project.rootProject.project(spec.moduleProjectPath)
            if (moduleProject.tasks.findByName(compileTaskName) !is KotlinNativeCompile) {
                throw GradleException(
                    "Runtime-loader module ${spec.moduleProjectPath} targets ${project.path}, but does not define $targetName. " +
                        "Add the target to the module or explicitly narrow runtimeLoaderHost.targets."
                )
            }
            moduleProject.tasks.named(compileTaskName, KotlinNativeCompile::class.java)
        }

        val targetRoot = project.layout.buildDirectory.dir("runtime-loader/$targetName")
        val workDirProvider = targetRoot.map { it.dir("work") }
        val outDirProvider = targetRoot.map { it.dir("out") }
        val outputName = extension.executableNames.orNull.orEmpty()[targetName]
            ?: when (targetName) {
                "mingwX64" -> if (legacyTarget != null) extension.executableName.get() else "app.exe"
                "iosArm64" -> if (legacyTarget != null) extension.executableName.get() else "RuntimeLoaderHost.framework"
                else -> extension.executableName.get()
            }
        val executableFile = outDirProvider.map { it.file(outputName) }
        val hostManifest = outDirProvider.map { it.file("runtime-loader-host.properties") }

        val targetBuild = registerNativeBuildTask(
            project = project,
            extension = extension,
            specs = specs,
            targetName = targetName,
            targetSuffix = targetSuffix,
            hostCompile = hostCompile,
            moduleCompiles = moduleCompiles,
            outputName = outputName,
            workDirProvider = workDirProvider,
            outDirProvider = outDirProvider,
        )

        specs.groupBy { it.outputFileName(targetName) }
            .filterValues { it.size > 1 }
            .keys
            .firstOrNull()
            ?.let { duplicate ->
                throw GradleException(
                    "Multiple runtime-loader modules targeting ${project.path}/$targetName use output '$duplicate'"
                )
            }

        configureNativeTargetPlatformExtras(project, targetName, targetSuffix, targetBuild)
        val stageResourcesTask = configureComposeResourcesStaging(
            project = project,
            extension = extension,
            targetName = targetName,
            targetSuffix = targetSuffix,
            targetBuild = targetBuild,
            outDirProvider = outDirProvider,
        )
        configureHostSdkExport(
            project = project,
            extension = extension,
            targetName = targetName,
            targetSuffix = targetSuffix,
            targetBuild = targetBuild,
            outDirProvider = outDirProvider,
        )
        val standaloneRunTask = configureStandaloneHostRunTask(
            project = project,
            extension = extension,
            targetName = targetName,
            targetSuffix = targetSuffix,
            targetBuild = targetBuild,
            stageResourcesTask = stageResourcesTask,
            outDirProvider = outDirProvider,
            executableFile = executableFile,
        )

        tasks.buildEveryTarget.configure { dependsOn(targetBuild) }
        if (legacyTarget != null || declaredTargets.isNotEmpty() || isCurrentNativeHostTarget(targetName)) {
            tasks.buildAll.configure { dependsOn(targetBuild) }
        }

        if (isCurrentNativeHostTarget(targetName)) {
            if (specs.isNotEmpty()) {
                tasks.check.configure { dependsOn(tasks.integrationAll) }
            } else if (standaloneRunTask != null) {
                currentRunTasks += standaloneRunTask
            }
            configureNativeTargetVerification(
                project = project,
                extension = extension,
                specs = specs,
                tasks = tasks,
                targetName = targetName,
                targetBuild = targetBuild,
                stageResourcesTask = stageResourcesTask,
                outDirProvider = outDirProvider,
                executableFile = executableFile,
                hostManifest = hostManifest,
                currentRunTasks = currentRunTasks,
            )
        }
    }

    private fun registerNativeBuildTask(
        project: Project,
        extension: RuntimeLoaderHostExtension,
        specs: List<RegisteredRuntimeLoaderModule>,
        targetName: String,
        targetSuffix: String,
        hostCompile: TaskProvider<KotlinNativeCompile>,
        moduleCompiles: Map<RegisteredRuntimeLoaderModule, TaskProvider<KotlinNativeCompile>>,
        outputName: String,
        workDirProvider: Provider<Directory>,
        outDirProvider: Provider<Directory>,
    ): TaskProvider<BuildNativeRuntimeLoaderTask> = project.tasks.register(
        "runtimeLoaderNativeBuild$targetSuffix",
        BuildNativeRuntimeLoaderTask::class.java,
    ) {
        group = "runtime loader"
        description = "Build Runtime Loader host/modules for $targetName."
        rootDirectory.set(project.rootProject.layout.projectDirectory)
        dependsOn(hostCompile)
        dependsOn(moduleCompiles.values)
        hostLibraries.from(hostCompile.map { it.libraries })
        hostKlib.from(hostCompile.flatMap { it.klibDirectory })
        moduleKlibs.from(moduleCompiles.values.map { it.flatMap { task -> task.klibDirectory } })
        nativeDependencyVersionEvidence.set(
            project.provider { collectDependencyVersionEvidence(project, specs, targetName) }
        )
        target.set(hostCompile.map { it.target })
        openWorld.set(extension.openWorld)
        releaseMode.set(extension.releaseMode)
        openWorldExportLibraries.set(extension.openWorldExportLibraries)
        openWorldExportSymbolFilters.set(
            project.provider {
                extension.openWorldExportSymbolFilters.get().entries.flatMap { (lib, filters) ->
                    filters.map { filter -> "$lib\t$filter" }
                }
            }
        )
        openWorldExcludeSymbols.set(extension.openWorldExcludeSymbols)
        entryPoint.set(extension.entryPoint)
        executableName.set(outputName)
        nativeLinkerOptions.set(
            project.provider {
                val userOptions = extension.linkerOptions.get() +
                    extension.targetLinkerOptions.orNull.orEmpty()[targetName].orEmpty()
                userOptions + composeNativeDefaultLinkerOptions(project, targetName, userOptions)
            }
        )
        workDirectory.set(workDirProvider)
        outputDirectory.set(outDirProvider)
        moduleDescriptors.set(
            project.provider {
                specs.map { spec ->
                    val compile = moduleCompiles.getValue(spec).get()
                    listOf(
                        spec.id,
                        compile.klibDirectory.get().asFile.absolutePath,
                        spec.outputFileName(targetName),
                    ).joinToString("\t")
                }
            }
        )
    }

    private fun collectDependencyVersionEvidence(
        project: Project,
        specs: List<RegisteredRuntimeLoaderModule>,
        targetName: String,
    ): List<String> {
        val sourceProjects = buildList {
            add(project)
            specs.mapTo(this) { project.rootProject.project(it.moduleProjectPath) }
        }.distinctBy { it.path }
        return sourceProjects.flatMap { sourceProject ->
            val configuration = sourceProject.configurations.getByName("${targetName}CompileKlibraries")
            configuration.incoming.resolutionResult.allDependencies.mapNotNull { dependency ->
                val requested = dependency.requested as? ModuleComponentSelector
                    ?: return@mapNotNull null
                val version = requested.version.takeIf { value ->
                    value.firstOrNull()?.isDigit() == true && '+' !in value && ',' !in value
                } ?: return@mapNotNull null
                "${requested.group}:${requested.module}\t$version"
            }
        }.distinct().sorted()
    }

    private fun configureNativeTargetPlatformExtras(
        project: Project,
        targetName: String,
        targetSuffix: String,
        targetBuild: TaskProvider<BuildNativeRuntimeLoaderTask>,
    ) {
        val composeNativeDirectories = composeNativeLibraryDirectories(project, targetSuffix)
        val systemLibraryDirectories = defaultNativeLibraryDirectories(project, targetName)
        val combinedDirectories = (composeNativeDirectories + systemLibraryDirectories).distinct()
        if (combinedDirectories.isNotEmpty()) {
            targetBuild.configure {
                nativeLinkDirectories.addAll(combinedDirectories)
            }
        }

        if (targetName == "mingwX64") {
            project.tasks.findByName("prepareWindowsX64SdlRuntime")?.let { sdlTask ->
                val sdlDirectory = project.layout.buildDirectory.dir("composeNativeApplication/windowsX64/sdl")
                targetBuild.configure {
                    dependsOn(sdlTask)
                    nativeLinkDirectories.add(sdlDirectory.map { it.asFile.absolutePath })
                    nativeRuntimeFiles.from(sdlDirectory.map { it.file("SDL3.dll") })
                }
            }
            project.configurations.findByName("composeNativeWindowsIcuData")?.let { icuData ->
                val stagedIcuData = project.layout.buildDirectory.file(
                    "runtime-loader/$targetName/runtime/icudtl.dat"
                )
                val prepareIcuDataName = "prepareRuntimeLoaderWindowsIcuData"
                val prepareIcuData = project.tasks.findByName(prepareIcuDataName)?.let {
                    project.tasks.named(prepareIcuDataName, Copy::class.java)
                } ?: project.tasks.register(prepareIcuDataName, Copy::class.java) {
                    from(icuData)
                    into(stagedIcuData.map { it.asFile.parentFile })
                    rename { "icudtl.dat" }
                }
                targetBuild.configure {
                    dependsOn(prepareIcuData)
                    nativeRuntimeFiles.from(stagedIcuData)
                }
            }
        }
    }

    private fun composeNativeDefaultLinkerOptions(
        project: Project,
        targetName: String,
        userOptions: List<String>,
    ): List<String> {
        if (project.extensions.findByName("composeNativeApplication") == null) return emptyList()
        return when {
            targetName.startsWith("linux") && "-lEGL" !in userOptions -> listOf("-lEGL")
            targetName.startsWith("macos") && userOptions.none { it == "-lSDL3" || it == "SDL3" } ->
                listOf("-lSDL3")
            else -> emptyList()
        }
    }

    private fun composeNativeLibraryDirectories(
        project: Project,
        targetSuffix: String,
    ): List<String> {
        val composeNative = project.extensions.findByName("composeNativeApplication") ?: return emptyList()
        val getterName = "get${targetSuffix}LibraryDirectories"
        val getter = composeNative.javaClass.methods.firstOrNull {
            it.name == getterName && it.parameterCount == 0
        } ?: return emptyList()
        val collection = getter.invoke(composeNative) as? FileCollection ?: return emptyList()
        return collection.files.filter { it.isDirectory }.map { it.absolutePath }
    }

    private fun defaultNativeLibraryDirectories(
        project: Project,
        targetName: String,
    ): List<String> {
        if (!isCurrentNativeHostTarget(targetName)) return emptyList()
        val candidates = when (targetName) {
            "linuxX64" -> listOf("/usr/lib", "/usr/lib/x86_64-linux-gnu", "/lib/x86_64-linux-gnu")
            "linuxArm64" -> listOf("/usr/lib", "/usr/lib/aarch64-linux-gnu", "/lib/aarch64-linux-gnu")
            "macosArm64" -> listOf("/opt/homebrew/opt/sdl3/lib", "/opt/homebrew/lib")
            "macosX64" -> listOf("/usr/local/opt/sdl3/lib", "/usr/local/lib")
            else -> emptyList()
        }
        return candidates.filter { project.file(it).isDirectory }
    }

    private fun configureComposeResourcesStaging(
        project: Project,
        extension: RuntimeLoaderHostExtension,
        targetName: String,
        targetSuffix: String,
        targetBuild: TaskProvider<BuildNativeRuntimeLoaderTask>,
        outDirProvider: Provider<Directory>,
    ): TaskProvider<Copy>? {
        if (!extension.stageComposeResources.get()) return null
        val aggregateTaskName = "${targetName}AggregateResources"
        if (project.tasks.findByName(aggregateTaskName) == null) return null
        val stageTask = project.tasks.register(
            "runtimeLoaderStageResources$targetSuffix",
            Copy::class.java,
        ) {
            group = "runtime loader"
            description = "Stage Compose Multiplatform resources for Runtime Loader target $targetName."
            dependsOn(targetBuild, aggregateTaskName)
            from(project.layout.buildDirectory.dir("kotlin-multiplatform-resources/aggregated-resources/$targetName"))
            into(outDirProvider.map { it.dir("resources") })
        }
        targetBuild.configure { finalizedBy(stageTask) }
        return stageTask
    }

    private fun configureHostSdkExport(
        project: Project,
        extension: RuntimeLoaderHostExtension,
        targetName: String,
        targetSuffix: String,
        targetBuild: TaskProvider<BuildNativeRuntimeLoaderTask>,
        outDirProvider: Provider<Directory>,
    ) {
        if (!extension.hostSdkExportDirectory.isPresent) return
        val exportTask = project.tasks.register(
            "runtimeLoaderExportHostSdk$targetSuffix",
            Copy::class.java,
        ) {
            group = "runtime loader"
            description = "Export host-sdk.properties for Runtime Loader target $targetName."
            dependsOn(targetBuild)
            from(outDirProvider.map { it.file("host-sdk.properties") })
            into(extension.hostSdkExportDirectory.map { it.dir(targetName) })
        }
        targetBuild.configure { finalizedBy(exportTask) }
    }

    private fun configureStandaloneHostRunTask(
        project: Project,
        extension: RuntimeLoaderHostExtension,
        targetName: String,
        targetSuffix: String,
        targetBuild: TaskProvider<BuildNativeRuntimeLoaderTask>,
        stageResourcesTask: TaskProvider<Copy>?,
        outDirProvider: Provider<Directory>,
        executableFile: Provider<RegularFile>,
    ): TaskProvider<Exec>? {
        if (!extension.openWorld.get() || targetName == "iosArm64") return null
        return project.tasks.register("runtimeLoaderNativeRun$targetSuffix", Exec::class.java) {
            group = "runtime loader"
            description = "Run the open-world Runtime Loader native host executable for $targetName."
            dependsOn(targetBuild)
            if (stageResourcesTask != null) {
                dependsOn(stageResourcesTask)
                environment("COMPOSE_RESOURCE_ROOT", outDirProvider.get().dir("resources").asFile.absolutePath)
            }
            executable = executableFile.get().asFile.absolutePath
            workingDir = outDirProvider.get().asFile
            args(extension.runArguments.get())
            environment(extension.runEnvironment.get())
        }
    }

    private fun configureNativeTargetVerification(
        project: Project,
        extension: RuntimeLoaderHostExtension,
        specs: List<RegisteredRuntimeLoaderModule>,
        tasks: NativeHostTasks,
        targetName: String,
        targetBuild: TaskProvider<BuildNativeRuntimeLoaderTask>,
        stageResourcesTask: TaskProvider<Copy>?,
        outDirProvider: Provider<Directory>,
        executableFile: Provider<RegularFile>,
        hostManifest: Provider<RegularFile>,
        currentRunTasks: MutableList<Any>,
    ) {
        specs.forEach { spec ->
            val suffix = spec.id.toTaskSuffix()
            val moduleOutputName = spec.outputFileName(targetName)
            val moduleFile = outDirProvider.map { it.file(moduleOutputName) }
            val moduleManifest = outDirProvider.map {
                it.file(moduleOutputName + ".runtime-loader.properties")
            }

            val smoke = project.tasks.register(
                "runtimeLoader${suffix}Smoke",
                SmokeNativeRuntimeLoaderTask::class.java,
            ) {
                group = "verification"
                description = "Smoke test runtime-loader module '${spec.id}' on $targetName."
                dependsOn(targetBuild)
                executable.set(executableFile)
                sharedLibrary.set(moduleFile)
                arguments.set(spec.smokeArguments)
                // Smoke entry points should terminate immediately. Keep a generous
                // floor for slow CI machines, but do not allow a hung native process
                // to consume the workflow-level timeout.
                timeoutSeconds.set(extension.verifyTimeoutSeconds.map { maxOf(it, 60.0) })
            }
            tasks.smokeAll.configure { dependsOn(smoke) }

            if (spec.verifyCompose) {
                project.tasks.register(
                    "runtimeLoader${suffix}VerifyUi",
                    VerifyNativeRuntimeLoaderTask::class.java,
                ) {
                    group = "verification"
                    description = "Verify UI integration for runtime-loader module '${spec.id}' on $targetName."
                    dependsOn(targetBuild)
                    executable.set(executableFile)
                    sharedLibrary.set(moduleFile)
                    arguments.set(spec.verifyArguments)
                    marker.set(spec.verifyMarker)
                    timeoutSeconds.set(extension.verifyTimeoutSeconds)
                }
            }

            val integration = project.tasks.register(
                "runtimeLoader${suffix}NativeIntegrationTest",
                NativeRuntimeLoaderIntegrationTestTask::class.java,
            ) {
                group = "verification"
                description = "Run Native integration checks for runtime-loader module '${spec.id}' on $targetName."
                dependsOn(targetBuild)
                executable.set(executableFile)
                sharedLibrary.set(moduleFile)
                this.hostManifest.set(hostManifest)
                this.moduleManifest.set(moduleManifest)
                smokeArguments.set(spec.smokeArguments)
                verifyCompose.set(spec.verifyCompose)
                verifyArguments.set(spec.verifyArguments)
                verifyMarker.set(spec.verifyMarker)
                timeoutSeconds.set(extension.verifyTimeoutSeconds)
            }
            tasks.integrationAll.configure { dependsOn(integration) }
            tasks.verifyAll.configure { dependsOn(integration) }
            if (targetName.startsWith("linux")) {
                project.tasks.register(
                    "runtimeLoader${suffix}LinuxIntegrationTest",
                    DefaultTask::class.java,
                ) {
                    group = "verification"
                    description = "Compatibility alias for the Native integration test for '${spec.id}'."
                    dependsOn(integration)
                }
            }

            val run = project.tasks.register(
                "runtimeLoader${suffix}Run",
                RunNativeRuntimeLoaderTask::class.java,
            ) {
                group = "runtime loader"
                description = "Run runtime-loader module '${spec.id}' on $targetName."
                dependsOn(targetBuild)
                if (stageResourcesTask != null) dependsOn(stageResourcesTask)
                executable.set(executableFile)
                sharedLibrary.set(moduleFile)
            }
            currentRunTasks += run
        }
    }

    private fun configureRunAlias(
        tasks: NativeHostTasks,
        specs: List<RegisteredRuntimeLoaderModule>,
        currentTargets: List<String>,
        currentRunTasks: List<Any>,
    ) {
        if (currentTargets.isEmpty() || specs.isEmpty()) {
            tasks.smokeAll.configure { enabled = false }
            tasks.verifyAll.configure { enabled = false }
            tasks.integrationAll.configure { enabled = false }
        }
        if (currentTargets.isEmpty() || currentRunTasks.isEmpty()) {
            tasks.runAlias.configure { enabled = false }
        } else if (currentRunTasks.size == 1) {
            tasks.runAlias.configure { dependsOn(currentRunTasks.single()) }
        } else {
            tasks.runAlias.configure {
                doLast {
                    throw GradleException(
                        "runtimeLoaderNativeRun is ambiguous with ${currentRunTasks.size} modules; " +
                            "run a runtimeLoader<ModuleId>Run task instead."
                    )
                }
            }
        }
    }
}

private fun isCurrentNativeHostTarget(target: String): Boolean {
    val os = System.getProperty("os.name").lowercase()
    val arch = System.getProperty("os.arch").lowercase()
    val x64 = arch in setOf("x86_64", "amd64", "x64")
    val arm64 = arch in setOf("aarch64", "arm64")
    return when (target) {
        "linuxX64" -> os.contains("linux") && x64
        "linuxArm64" -> os.contains("linux") && arm64
        "macosX64" -> os.contains("mac") && x64
        "macosArm64" -> os.contains("mac") && arm64
        "mingwX64" -> os.contains("windows") && x64
        else -> false
    }
}

private fun String.toTaskSuffix(): String =
    split(Regex("[^A-Za-z0-9]+"))
        .filter { it.isNotBlank() }
        .joinToString("") { it.replaceFirstChar { c -> c.uppercase() } }
        .ifEmpty { "Module" }
