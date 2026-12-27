# Changelog

## 0.2.5

Faster native static-cache builds, extensionless host executable support, and streamlined CI releases.

- Handle extensionless host `executableName` values (e.g. `echo` without `.kexe` / `.exe`) across Linux ELF, Apple Mach-O, and Windows PE backends before post-link stripping/export steps.
- Parse KLIB `default/manifest` files directly in-process instead of spawning `klib info` per library, content-hash local KLIBs to avoid unnecessary cascading cache rebuilds, and parallelize independent static-cache builds across a DAG worker pool.
- Cache `~/.konan` and SDL3 across CI jobs and run fast library/plugin verification directly before Maven Central publishing on release tags while keeping full multi-platform validation on `main`.

## 0.2.4

Publish shared `nativeMain`, `posixDynamicMain`, and `iosMain` KMP metadata.

- Promote `src/nativeShared/kotlin` (`NativeRuntimeLoader`, `NativeLoadedCode`, metadata models) into a real `nativeMain` intermediate source set (with `posixDynamicMain` and `iosMain` inheriting from it) so downstream KMP libraries compiling intermediate native metadata (e.g. `desktopNativeMain`, `nativeMain`) resolve `NativeRuntimeLoader` cleanly.

## 0.2.3

Open-world Native host run/staging ergonomics and Linux ELF `--as-needed` linking.

- Register `runtimeLoaderNativeRun<Target>` (and host-target `runtimeLoaderNativeRun`) tasks for standalone open-world Native hosts, automatically stage Compose Multiplatform resources when `<targetName>AggregateResources` exists, inherit Compose Native linker defaults, and support optional `hostSdkExportDirectory` export.
- Pass `-Wl,--as-needed` during Linux ELF host linking so unreferenced transitive shared libraries are not recorded in `DT_NEEDED`.

## 0.2.2

Pass `-no-default-libs` alongside `-nostdlib` during Native host linking.

- Prevent `kotlinc-native` from auto-loading distribution platform KLIBs during final linking, avoiding duplicate `unique_name` KLIB loader errors when Apple platform KLIB manifests are sanitized for older Xcode SDKs (such as `_LocationEssentials` on Xcode 16.4).

## 0.2.1

Cross-platform Native build fixes and unified Maven Central publication for the Gradle plugins.

- Enable `-ffunction-sections -fdata-sections` for `linux_arm64` static caches and `-Wl,--gc-sections` during `linux_arm64` host linking (with cross-toolchain `strip` in `releaseMode`).
- Prune unreferenced Kotlin/Native distribution platform KLIBs before caching/linking and omit unavailable active-SDK `-framework` linker options in the Apple Mach-O backend for compatibility with older Xcode SDKs.
- Keep `iosArm64` demo targets on official `org.jetbrains.compose.*` coordinates while routing desktop-native targets through `desktopNativeMain`.
- Publish the `dev.brahmkshatriya.runtime-loader.host` and `dev.brahmkshatriya.runtime-loader.module` Gradle plugins directly to Maven Central alongside the KMP library.

## 0.2.0

Kotlin 2.5.0 toolchain upgrade, open-world host SDK mode, and release-mode binary optimization.

- Upgrade the supported Kotlin/Native toolchain to Kotlin `2.5.0`, AGP `9.5.3`, and Compose `1.14.0-alpha01` (dropping `macosX64`, which Kotlin `2.5.0` no longer supports).
- Add open-world Native host mode (`openWorld`, `openWorldExportLibraries`, `openWorldExportSymbolFilters`, `openWorldExcludeSymbols`) and `StandaloneNativeModulePipeline` so external repositories can compile and link compatible Native modules against a host SDK (`host-sdk.properties`).
- Add `releaseMode` for Native host and module builds (`-Xbinary=smallBinary=true`, `--icf=safe`/`-O2`, and symbol-table stripping preserving `.dynsym`).
- Guard `loadCode` and `loadVerifiedCode` against double-resumption resource leaks with atomic one-shot resumption.

## 0.1.3

Release-fixture compatibility fix.

- Restore the root Kotlin Multiplatform `apply false` declaration required for sibling projects to share the Kotlin/Native build service under Gradle 9.6 and Kotlin 2.4.20.

## 0.1.2

Consumer-facing Gradle plugin cleanup.

- Remove the redundant standalone Compose Native compatibility plugin; host and module plugins apply the required Native dependency alignment automatically.
- Remove stale demo and fixture Gradle configuration that duplicated existing plugin management or Compose desktop dependency behavior.

## 0.1.1

Release workflow follow-up.

- Split Maven Central and Gradle Plugin Portal publishing into independent jobs so either destination can be retried without republishing the other.

## 0.1.0

First non-alpha release after cross-platform release validation.

- Execute Kotlin/Native `.bat`/`.cmd` tool launchers through `cmd.exe` on Windows, including `klib`
  inspection and Runtime Loader's patched `kotlinc-native` wrapper.
- Validate the full Linux/Windows/macOS platform matrix on pushes to `main`; Maven Central and the
  Gradle Plugin Portal remain tag-only publication steps.
- Install the remaining SDL3 X11 development dependencies required by Ubuntu runners and make the
  macOS SDL framework lookup tolerant of the official DMG/XCFramework layout.
- Update failed-run artifact upload to the current GitHub Actions runtime.
- Patch ELF64 symbol visibility and weak bindings directly so Linux Native runtime linking does not
  depend on host `objcopy`/`llvm-objcopy` version-specific options.
- Normalize MinGW static-cache directory names so Maven KLIB identities containing `:` build on
  native Windows filesystems as well as cross-build hosts.
- Use Kotlin/Native response files for long Windows compiler invocations so large cache graphs do
  not exceed the `cmd.exe` command-line limit, and use `objcopy` response files for large PE cache
  ABI extraction commands that exceed the native Windows `CreateProcess` command-line limit.
- Ignore Apple archive symbol-table pseudo-members such as `__.SYMDEF SORTED` when rebuilding
  patched Kotlin/Native caches with Xcode `ar`.
- Pass macOS Kotlin exports directly to the Apple linker instead of an exported-symbol list whose
  comment syntax truncates Kotlin/Native mangled names containing `#`.
- Explicitly externalize each Mach-O module's Kotlin/Native init symbol from the raw cache symbol
  table so the module bootstrap can resolve it even when Darwin `nm -g` intentionally hides it.

## 0.1.0-alpha02

Release-CI portability fixes after the unpublished `0.1.0-alpha01` validation run.

- Install the SDL3 XScreenSaver build dependency on Ubuntu release runners.
- Select the macOS slice from SDL3's release XCFramework instead of assuming a root framework.
- Resolve LLVM tools portably on native Windows from Kotlin/Native or the runner LLVM installation.
- Use the host path separator and Windows `.exe` lookup when spawning external tools.

## 0.1.0-alpha01

Initial public alpha.

- Common `LoadedCode.createEntry<T>()` consumer API across JVM, Android, Wasm, and Native.
- Consumer-owned module contracts and generated mechanical entry bridges.
- Kotlin/Native same-runtime module loading for Linux x64 and Windows x64, including Compose and
  exact shared host state verification.
- Linux arm64 and macOS x64/arm64 Native backends with cross-build/source validation.
- iOS arm64 signed-framework path with host-provided Apple signing material and a mandatory
  application-owned trust verifier before signing.
- Multi-target Native host inference and target-specific linker/output configuration.
- Consumer-selected Compose Native fork alignment instead of a Runtime Loader-owned Compose version.
- Maven/Gradle publication metadata, Maven-only external-consumer verification, and configuration
  cache compatibility declaration.
- Tag-gated GitHub Actions release publication with Linux, native Windows, macOS/iOS framework,
  Maven Central, and Gradle Plugin Portal stages.

Known alpha limitations:

- Native module ABI depends on Kotlin/Native compiler/cache/linker internals; `0.1.x` is pinned to
  Kotlin `2.4.20`.
- Linux arm64, macOS, and iOS still require final runtime validation on matching hardware/OS.
- Runtime Loader validates Native compatibility but intentionally does not define an extension-store
  trust/signature format. Consumers must authenticate downloaded artifacts before loading them.
