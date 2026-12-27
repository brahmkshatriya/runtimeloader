package dev.brahmkshatriya.runtimeloader.gradle

import org.gradle.api.Action
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import javax.inject.Inject

abstract class RuntimeLoaderEntrySpec @Inject constructor(objects: ObjectFactory) {
    /** Fully-qualified interface/base type that the generated entry must implement. */
    val contract: Property<String> = objects.property(String::class.java)

    /** Fully-qualified no-argument implementation class instantiated by the generated entry. */
    val implementation: Property<String> = objects.property(String::class.java)
}

abstract class RuntimeLoaderModuleExtension @Inject constructor(objects: ObjectFactory) {
    val api: Property<ProjectDependency> = objects.property(ProjectDependency::class.java)
    val hosts: ListProperty<ProjectDependency> = objects.listProperty(ProjectDependency::class.java)
    val moduleId: Property<String> = objects.property(String::class.java)
    val outputFileName: Property<String> = objects.property(String::class.java)
    val windowsOutputFileName: Property<String> = objects.property(String::class.java)
    val appleOutputFileName: Property<String> = objects.property(String::class.java)
    val iosOutputFileName: Property<String> = objects.property(String::class.java)
    val androidMinSdk: Property<Int> = objects.property(Int::class.java).convention(24)
    val entry: RuntimeLoaderEntrySpec = objects.newInstance(RuntimeLoaderEntrySpec::class.java)

    fun entry(configure: Action<RuntimeLoaderEntrySpec>) {
        configure.execute(entry)
    }

    // Development verification only; these do not describe or instantiate the loaded code.
    val smokeArguments: ListProperty<String> = objects.listProperty(String::class.java).convention(listOf("--smoke"))
    val verifyCompose: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val verifyArguments: ListProperty<String> = objects.listProperty(String::class.java).convention(listOf("--verify-compose"))
    val verifyMarker: Property<String> = objects.property(String::class.java).convention("runtime-loaded composable: rendering")
}

abstract class RuntimeLoaderHostExtension @Inject constructor(objects: ObjectFactory) {
    val entryPoint: Property<String> = objects.property(String::class.java)
    val jvmMainClass: Property<String> = objects.property(String::class.java)
    val wasmModuleRunner: Property<String> = objects.property(String::class.java)

    /**
     * Legacy/single-target selector. When neither [target] nor [targets] is configured, Runtime
     * Loader infers every supported Kotlin/Native target present in the project.
     */
    val target: Property<String> = objects.property(String::class.java)
    val targets: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /** Single-target/default output name. */
    val executableName: Property<String> = objects.property(String::class.java).convention("app.kexe")

    /** Per-target executable/framework name overrides for a multi-target host. */
    val executableNames: MapProperty<String, String> =
        objects.mapProperty(String::class.java, String::class.java).convention(emptyMap())

    /** Linker options applied to every configured Native target. */
    val linkerOptions: ListProperty<String> = objects.listProperty(String::class.java).convention(emptyList())

    /** Additional linker options keyed by Kotlin/Native target name. */
    @Suppress("UNCHECKED_CAST")
    val targetLinkerOptions: MapProperty<String, List<String>> =
        objects.mapProperty(String::class.java, List::class.java as Class<List<String>>).convention(emptyMap())

    val verifyTimeoutSeconds: Property<Double> = objects.property(Double::class.java).convention(8.0)

    /**
     * When `true`, allows building a Native host without in-tree `runtimeLoaderModule` projects,
     * exporting the host Kotlin/Compose ABI and writing `host-sdk.properties` so separately built
     * external repositories can compile and link compatible Native modules against this host.
     */
    val openWorld: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /**
     * When `true`, builds Kotlin/Native static caches and host/module binaries without `-g` debug
     * info, with `-Xbinary=smallBinary=true` (enabling `-O1` cache codegen), `--icf=safe`/`-O2`
     * linking, and ELF symbol-table stripping (preserving `.dynsym` for dynamic loading).
     */
    val releaseMode: Property<Boolean> = objects.property(Boolean::class.java).convention(false)

    /**
     * Optional allowlist of KLIB unique names (exact match or trailing `*` prefix match) whose
     * symbols are exported in [openWorld] mode. When empty, all non-cinterop libraries are exported.
     */
    val openWorldExportLibraries: ListProperty<String> =
        objects.listProperty(String::class.java).convention(emptyList())

    /**
     * Optional per-library symbol substring filters (keyed by KLIB unique name). When configured
     * for a library, only symbols containing at least one filter string are exported in [openWorld]
     * mode, allowing `--gc-sections` to prune unused app-internal code from that library.
     */
    @Suppress("UNCHECKED_CAST")
    val openWorldExportSymbolFilters: MapProperty<String, List<String>> =
        objects.mapProperty(String::class.java, List::class.java as Class<List<String>>).convention(emptyMap())

    /**
     * Optional symbol substrings excluded from [openWorld] exports (e.g., internal Compose packages
     * that external modules never call directly).
     */
    val openWorldExcludeSymbols: ListProperty<String> =
        objects.listProperty(String::class.java).convention(emptyList())

    /**
     * Optional directory where each target's generated `host-sdk.properties` is exported under
     * `<hostSdkExportDirectory>/<targetName>/host-sdk.properties` for separately built external
     * module repositories.
     */
    val hostSdkExportDirectory: DirectoryProperty = objects.directoryProperty()

    /**
     * When `true` and the host project configures Compose Multiplatform resources
     * (`<targetName>AggregateResources`), automatically stages aggregated resources into
     * `build/runtime-loader/<targetName>/out/resources` and sets `COMPOSE_RESOURCE_ROOT` for host
     * run tasks.
     */
    val stageComposeResources: Property<Boolean> =
        objects.property(Boolean::class.java).convention(true)

    /** Optional command-line arguments passed to standalone `runtimeLoaderNativeRun<Target>` tasks. */
    val runArguments: ListProperty<String> =
        objects.listProperty(String::class.java).convention(emptyList())

    /** Optional environment variables passed to standalone `runtimeLoaderNativeRun<Target>` tasks. */
    val runEnvironment: MapProperty<String, String> =
        objects.mapProperty(String::class.java, String::class.java).convention(emptyMap())
}
