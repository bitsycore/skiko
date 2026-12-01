package org.jetbrains.skiko.build.configuration

import java.io.File
import kotlin.collections.plus
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.Usage
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.TaskProvider
import org.gradle.kotlin.dsl.getByName
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.tasks.CInteropProcess
import org.jetbrains.skiko.build.context.SkikoModuleKind
import org.jetbrains.skiko.build.context.SkikoProjectContext
import org.jetbrains.skiko.build.context.registerOrGetSkiaDirProvider
import org.jetbrains.skiko.build.cpp.CompileSkikoCppTask
import org.jetbrains.skiko.build.cpp.LinkSkikoTask
import org.jetbrains.skiko.build.cpp.PatchSkiaSymbolsTask
import org.jetbrains.skiko.build.cpp.WriteCInteropDefFile
import org.jetbrains.skiko.build.symbols.HideSkiaSymbolsTask
import org.jetbrains.skiko.build.dependencies.TargetEnv
import org.jetbrains.skiko.build.utils.Arch
import org.jetbrains.skiko.build.utils.OS
import org.jetbrains.skiko.build.utils.compilerForTarget
import org.jetbrains.skiko.build.utils.hostArch
import org.jetbrains.skiko.build.utils.isCompatibleWithHost
import org.jetbrains.skiko.build.utils.joinToTitleCamelCase
import org.jetbrains.skiko.build.utils.linkerForTarget
import org.jetbrains.skiko.build.utils.mutableListOfLinkerOptions
import org.jetbrains.skiko.build.utils.projectDirs
import org.jetbrains.skiko.build.utils.registerSkikoTask

private val nativeSymbolSourcesOsAttribute =
    Attribute.of("org.jetbrains.skiko.nativeSymbolSources.os", String::class.java)

private val nativeSymbolSourcesArchAttribute =
    Attribute.of("org.jetbrains.skiko.nativeSymbolSources.arch", String::class.java)

private val nativeSymbolSourcesUikitSimAttribute =
    Attribute.of("org.jetbrains.skiko.nativeSymbolSources.uikitSim", String::class.java)

private const val NATIVE_SYMBOL_SOURCES_USAGE = "skiko-native-symbol-sources"

fun String.withSuffix(isUikitSim: Boolean = false) =
    this + if (isUikitSim) "Sim" else ""

fun KotlinTarget.isUikitSimulator() =
    name.contains("Simulator", ignoreCase = true) || name == "tvosX64" // x64 tvOS is implicitly a simulator

fun Project.findXcodeSdkRoot(): String {
    val defaultPath = "/Applications/Xcode.app/Contents/Developer/Platforms"
    if (File(defaultPath).exists()) {
        return defaultPath.also {
            println("findXcodeSdkRoot = $it")
        }
    }

    return (project.property("skiko.ci.xcodehome") as? String)?.let {
        val sdkPath = it + "/Platforms"
        println("findXcodeSdkRoot = $sdkPath")
        sdkPath
    } ?: error("gradle property `skiko.ci.xcodehome` is not set")
}

private fun SkikoProjectContext.configureNativeSymbolSourcesElements(
    os: OS,
    arch: Arch,
    isUikitSim: Boolean,
    symbolSources: List<String>,
    builtBy: TaskProvider<*>
) = with(project) {
    configurations.create("nativeSymbolSourcesElements${joinToTitleCamelCase(os.idWithSuffix(isUikitSim), arch.id)}") {
        isCanBeConsumed = true
        isCanBeResolved = false

        attributes {
            attribute(nativeSymbolSourcesOsAttribute, os.name)
            attribute(nativeSymbolSourcesArchAttribute, arch.name)
            attribute(nativeSymbolSourcesUikitSimAttribute, isUikitSim.toString())
            attribute(
                Usage.USAGE_ATTRIBUTE,
                objects.named(Usage::class.java, NATIVE_SYMBOL_SOURCES_USAGE)
            )
        }

        symbolSources.forEach { source ->
            outgoing.artifact(file(source)) {
                this.builtBy(builtBy)
            }
        }
    }
}

fun SkikoProjectContext.nativeSymbolSourcesFor(
    os: OS,
    arch: Arch,
    isUikitSim: Boolean,
): Configuration = with(project) {
    configurations.create("nativeSymbolSources${joinToTitleCamelCase(os.idWithSuffix(isUikitSim), arch.id)}") {
        isCanBeConsumed = false
        isCanBeResolved = true

        attributes {
            attribute(nativeSymbolSourcesOsAttribute, os.name)
            attribute(nativeSymbolSourcesArchAttribute, arch.name)
            attribute(nativeSymbolSourcesUikitSimAttribute, isUikitSim.toString())
            attribute(
                Usage.USAGE_ATTRIBUTE,
                objects.named(Usage::class.java, NATIVE_SYMBOL_SOURCES_USAGE)
            )
        }
    }
}

fun SkikoProjectContext.compileNativeBridgesTask(
    os: OS, arch: Arch, isUikitSim: Boolean
): TaskProvider<CompileSkikoCppTask> = with (this.project) {
    val skiaNativeDir = registerOrGetSkiaDirProvider(os, arch, isUikitSim = isUikitSim)

    val actionName = "compileNativeBridges".withSuffix(isUikitSim = isUikitSim)

    return project.registerSkikoTask<CompileSkikoCppTask>(actionName, os, arch) {
        dependsOn(skiaNativeDir)
        val unpackedSkia = skiaNativeDir.get()

        compiler.set(compilerForTarget(os, arch))
        buildTargetOS.set(os)
        if (isUikitSim) {
            buildSuffix.set("sim")
        }
        buildTargetArch.set(arch)
        buildVariant.set(buildType)

        when (os) {
            OS.IOS -> {
                val sdkRoot = findXcodeSdkRoot()
                val iphoneOsSdk = "$sdkRoot/iPhoneOS.platform/Developer/SDKs/iPhoneOS.sdk"
                val iphoneSimSdk = "$sdkRoot/iPhoneSimulator.platform/Developer/SDKs/iPhoneSimulator.sdk"
                val iosArchFlags = when (arch) {
                    Arch.Arm64 -> arrayOf(
                        "-target", if (isUikitSim) "arm64-apple-ios-simulator" else "arm64-apple-ios",
                        "-isysroot", if (isUikitSim) iphoneSimSdk else iphoneOsSdk,
                        if (isUikitSim) "-mios-simulator-version-min=12.0" else "-mios-version-min=12.0"
                    )
                    Arch.X64 -> arrayOf(
                        "-target", "x86_64-apple-ios-simulator",
                        "-mios-version-min=12.0",
                        "-isysroot", iphoneSimSdk
                    )
                    else -> throw GradleException("Unsupported arch: $arch")
                }
                flags.set(listOf(
                    *iosArchFlags,
                    *buildType.clangFlags,
                    "-stdlib=libc++",
                    *skiaPreprocessorFlags(OS.IOS, buildType),
                ))
            }
            OS.TVOS -> {
                val sdkRoot = findXcodeSdkRoot()
                val tvOsSdk = "$sdkRoot/AppleTVOS.platform/Developer/SDKs/AppleTVOS.sdk"
                val tvSimSdk = "$sdkRoot/AppleTVSimulator.platform/Developer/SDKs/AppleTVSimulator.sdk"
                val tvosArchFlags = when (arch) {
                    Arch.Arm64 -> arrayOf(
                        "-target", if (isUikitSim) "arm64-apple-tvos-simulator" else "arm64-apple-tvos",
                        if (isUikitSim) "-mappletvsimulator-version-min=12.0" else "-mappletvos-version-min=12.0" ,
                        "-isysroot", if (isUikitSim) tvSimSdk else tvOsSdk,
                    )
                    Arch.X64 -> arrayOf(
                        "-target", "x86_64-apple-tvos-simulator",
                        "-mappletvsimulator-version-min=12.0",
                        "-isysroot", tvSimSdk
                    )
                    else -> throw GradleException("Unsupported arch: $arch")
                }
                flags.set(listOf(
                    *tvosArchFlags,
                    *buildType.clangFlags,
                    "-stdlib=libc++",
                    *skiaPreprocessorFlags(OS.TVOS, buildType),
                ))
            }
            OS.MacOS -> {
                compiler.set(project.appleToolchainExecutableOrDefault("clang++", compiler.get()))
                flags.set(listOf(
                    *project.appleMacOsSdkFlags().toTypedArray(),
                    *buildType.clangFlags,
                    *skiaPreprocessorFlags(OS.MacOS, buildType),
                    when(arch) {
                        Arch.Arm64 -> "-arch arm64"
                        Arch.X64 -> "-arch x86_64"
                        else -> error("Unexpected arch: $arch for $os")
                    }
                ))
            }
            OS.Linux -> {
                val archFlags = if (arch == Arch.Arm64) arrayOf(
                    // Always inline atomics for ARM64 to prevent linking incompatibility issues after updating GCC to 10
                    "-mno-outline-atomics",
                ) else arrayOf()
                val linuxFlags = mutableListOf(
                    *buildType.clangFlags,
                    "-fPIC",
                    "-fno-rtti",
                    "-fno-exceptions",
                    "-fvisibility=hidden",
                    "-fvisibility-inlines-hidden",
                    *archFlags,
                    *skiaPreprocessorFlags(OS.Linux, buildType)
                )
                // Add sysroot for ARM64 cross-compilation
                if (arch == Arch.Arm64 && hostArch != Arch.Arm64) {
                    linuxFlags.add(0, "--sysroot=/opt/arm-gnu-toolchain/aarch64-none-linux-gnu/libc")
                }
                flags.set(linuxFlags)
            }
            OS.Windows -> {
                // Route 1a: compile the native (nativeJsMain/cpp) bridge with clang-cl
                // (CompileSkikoCppTask selects VisualCppCompilerArgBuilder for Windows),
                // exporting the flat org_jetbrains_skia_* symbols via SKIKO_WINDOWS_DLL.
                flags.set(listOf(
                    *buildType.winCompilerFlags,
                    "-DSKIKO_WINDOWS_DLL",
                    *skiaPreprocessorFlags(OS.Windows, buildType),
                ))
            }
            else -> throw GradleException("$os not yet supported")
        }

        val srcDirs = projectDirs("src/commonMain/cpp/common", "src/nativeNativeJs/cpp", "src/nativeJsMain/cpp") +
                if (skiko.includeTestHelpers) projectDirs("src/nativeJsTest/cpp") else emptyList()
        sourceRoots.set(srcDirs)

        includeHeadersNonRecursive(projectDir.resolve("src/nativeJsMain/cpp"))
        includeHeadersNonRecursive(projectDir.resolve("src/commonMain/cpp/common/include"))
        if (kind == SkikoModuleKind.EXTENSION) {
            val coreProjectDir = project.rootProject.projectDir
            includeHeadersNonRecursive(coreProjectDir.resolve("src/nativeJsMain/cpp"))
            includeHeadersNonRecursive(coreProjectDir.resolve("src/commonMain/cpp/common/include"))
        }
        includeHeadersNonRecursive(skiaHeadersDirs(unpackedSkia))
    }
}

fun configureCinterop(
    cinteropName: String,
    os: OS,
    arch: Arch,
    target: KotlinNativeTarget,
    targetString: String,
    linkerOpts: List<String>,
) {
    val tasks = target.project.tasks
    val taskNameSuffix = joinToTitleCamelCase(os.idWithSuffix(isUikitSim = target.isUikitSimulator()), arch.id)
    val writeCInteropDef = tasks.register("writeCInteropDef$taskNameSuffix", WriteCInteropDefFile::class.java) {
        this.linkerOpts.set(linkerOpts)
        outputFile.set(project.layout.buildDirectory.file("cinterop/$targetString/$cinteropName.def"))
    }
    tasks.withType(CInteropProcess::class.java).configureEach {
        if (konanTarget == target.konanTarget) {
            dependsOn(writeCInteropDef)
        }
    }
    target.compilations.getByName("main") {
        cinterops.create(cinteropName).apply {
            definitionFile.set(writeCInteropDef.flatMap { it.outputFile })
        }
    }
}

fun SkikoProjectContext.configureNativeTarget(
    os: OS,
    arch: Arch,
    target: KotlinNativeTarget,
    coreNativeSymbolSourcesFor: ((OS, Arch, Boolean) -> Configuration)? = null
) = with(this.project) {
    if (!os.isCompatibleWithHost) return
    if (os == OS.Windows) {
        this@configureNativeTarget.configureWindowsNativeTarget(arch, target)
        return
    }

    if (kind != SkikoModuleKind.EXTENSION) {
        target.generateVersion(os, arch, skiko)
    }
    val isUikitSim = target.isUikitSimulator()

    val targetString = "${os.idWithSuffix(isUikitSim = isUikitSim)}-${arch.id}"

    val unzipper = registerOrGetSkiaDirProvider(os, arch, isUikitSim)
    val unpackedSkia = unzipper.get()
    val skiaDir = unpackedSkia.absolutePath

    val bridgesLibrary = layout.buildDirectory.file("nativeBridges/static/$targetString/$nativeBridgesLibPrefix-$targetString.a")
    val bridgesLibraryPath = bridgesLibrary.get().asFile.absolutePath

    // For iOS/tvOS we patch every library so that public Skia symbols are
    // renamed, preventing conflicts when multiple Skia copies are present in
    // the same app binary. Many C++ Itanium-mangled symbols are rewritten by
    // inserting the `skiko` namespace into the mangled name; C symbols and
    // unsupported shapes fall back to a "_skiko" suffix.
    val requiresSymbolPatching = os == OS.IOS || os == OS.TVOS
    val patchedLibsDir = layout.buildDirectory.dir("nativeBridges/patched/$targetString").get().asFile

    val skiaBinDir = "$skiaDir/out/${buildType.id}-$targetString"
    val resolvedBinaryInputs = resolveBinaryInputs(os, arch, TargetEnv.NATIVE, skiaBinDir)
    val nativeArchives = resolvedBinaryInputs.staticArchivePaths.distinct()
    val allLibraries = if (requiresSymbolPatching) {
        nativeArchives.map { lib ->
            "${patchedLibsDir.absolutePath}/${File(lib).name}"
        } + "${patchedLibsDir.absolutePath}/$nativeBridgesLibPrefix-$targetString.a"
    } else {
        nativeArchives + bridgesLibraryPath
    }

    val hiddenSymbolsFile = layout.buildDirectory.file(
        "nativeHiddenSymbols/$targetString/${if (os.isLinux) "symbols.map" else "symbols.txt"}"
    )
    val hiddenSymbolSources = if (requiresSymbolPatching) {
        val patchedBaseLibraries = nativeArchives.map { lib -> "${patchedLibsDir.absolutePath}/${File(lib).name}" }
        val patchedBridgeLibrary = "${patchedLibsDir.absolutePath}/${nativeBridgesLibPrefix}-$targetString.a"
        patchedBaseLibraries + patchedBridgeLibrary
    } else {
        nativeArchives
    }
    val hideSkiaSymbols = project.registerSkikoTask<HideSkiaSymbolsTask>(
        "hideSkiaSymbols".withSuffix(isUikitSim = isUikitSim),
        os,
        arch
    ) {
        targetOs.set(os)
        symbolExtractorCommand.set(if (os == OS.IOS || os == OS.TVOS) listOf("xcrun", "nm") else listOf("nm"))
        symbolSourceLibraries.from(hiddenSymbolSources.map { File(it) })
        outputFile.set(hiddenSymbolsFile)
    }

    val linkerFlags = when (os) {
        OS.MacOS -> {
            configureCinterop(cinteropName, os, arch, target, targetString, resolvedBinaryInputs.frameworks)
            mutableListOfLinkerOptions(resolvedBinaryInputs.frameworks + resolvedBinaryInputs.linkFlags + listOf(
                "-unexported_symbols_list",
                hiddenSymbolsFile.get().asFile.absolutePath
            ))
        }
        OS.IOS -> {
            // list of linker options to be included into klib, which are needed for skiko consumers
            // https://github.com/JetBrains/compose-multiplatform/issues/3178
            // Important! Removing or renaming cinterop-uikit publication might cause compile error
            // for projects depending on older Compose/Skiko transitively https://youtrack.jetbrains.com/issue/KT-60399
            configureCinterop("uikit", os, arch, target, targetString, resolvedBinaryInputs.frameworks)
            mutableListOfLinkerOptions(resolvedBinaryInputs.frameworks + resolvedBinaryInputs.linkFlags + listOf(
                "-unexported_symbols_list",
                hiddenSymbolsFile.get().asFile.absolutePath
            ))
        }
        OS.TVOS -> {
            configureCinterop("uikit", os, arch, target, targetString, resolvedBinaryInputs.frameworks)
            mutableListOfLinkerOptions(resolvedBinaryInputs.frameworks + resolvedBinaryInputs.linkFlags + listOf(
                "-unexported_symbols_list",
                hiddenSymbolsFile.get().asFile.absolutePath
            ))
        }
        OS.Linux -> {
            val options = mutableListOf(
                "-L/usr/lib64",
                "-L/usr/lib/${if (arch == Arch.Arm64) "aarch64" else "x86_64"}-linux-gnu",
            )
            options.addAll(resolvedBinaryInputs.directStaticArchivePaths)
            options.addAll(resolvedBinaryInputs.dynamicLibNames.map { "-l$it" })
            options.addAll(resolvedBinaryInputs.linkFlags)
            // When cross-compiling for ARM64 from x64, use the ARM toolchain sysroot
            if (arch == Arch.Arm64 && hostArch != Arch.Arm64) {
                // ARM GNU toolchain sysroot paths
                options.add(0, "-L/opt/arm-gnu-toolchain/aarch64-none-linux-gnu/libc/lib64")
                options.add(1, "-L/opt/arm-gnu-toolchain/aarch64-none-linux-gnu/libc/usr/lib64")
            }
            options.add("--version-script=${hiddenSymbolsFile.get().asFile.absolutePath}")
            mutableListOfLinkerOptions(options)
        }
        else -> mutableListOf()
    }
    if (skiko.includeTestHelpers) {
        linkerFlags.addAll(when (os) {
            OS.Linux -> listOf(
                "-linker-option", "-lX11",
                "-linker-option", "-lGLX",
            )
            else -> emptyList()
        })
    }

    // For some reason since 1.8.0 we need to set freeCompilerArgs for binaries AND for compilations
    target.binaries.all {
        freeCompilerArgs += allLibraries.map { listOf("-include-binary", it) }.flatten() + linkerFlags
    }

    target.compilations.all {
        compilerOptions.configure {
            freeCompilerArgs.addAll(
                allLibraries.flatMap { listOf("-include-binary", it) } + linkerFlags
            )
        }
    }

    val crossCompileTask = compileNativeBridgesTask(os, arch, isUikitSim = isUikitSim)

    // TODO: move to LinkSkikoTask.
    val actionName = "linkNativeBridges".withSuffix(isUikitSim = isUikitSim)
    val linkTask = project.registerSkikoTask<Exec>(actionName, os, arch) {
        dependsOn(crossCompileTask)
        val objectFilesDir = crossCompileTask.map { it.outDir.get() }
        val objectFiles = project.fileTree(objectFilesDir) {
            include("**/*.o")
        }
        inputs.files(objectFiles)
        val outDir = layout.buildDirectory.dir("nativeBridges/static/$targetString").get().asFile
        val staticLib = "$nativeBridgesLibPrefix-$targetString.a"
        workingDir = outDir
        when (os) {
            OS.Linux -> {
                executable = if (arch == Arch.Arm64 && hostArch != Arch.Arm64) "aarch64-linux-gnu-ar" else "ar"
                argumentProviders.add { listOf("-crs", staticLib) }
            }
            OS.MacOS, OS.IOS, OS.TVOS -> {
                executable = "libtool"
                argumentProviders.add { listOf("-static", "-o", staticLib) }
            }
            else -> error("Unexpected OS for native bridges linking: $os")
        }
        argumentProviders.add { objectFiles.files.map { it.absolutePath } }
        file(outDir).mkdirs()
        outputs.dir(outDir)
    }

    // For iOS/tvOS: patch all Skia + skiko-bridge symbols after linking.
    val compilationDependency = if (requiresSymbolPatching) {
        val patchActionName = "patchSkikoSymbols".withSuffix(isUikitSim = isUikitSim)
        val coreSymbolSources = if (kind == SkikoModuleKind.EXTENSION && dependsOnCore) {
            val symbolSources = coreNativeSymbolSourcesFor?.invoke(os, arch, isUikitSim)
                ?: error("Core native symbol sources must be configured for $os $arch")
            files(symbolSources)
        } else {
            null
        }
        project.registerSkikoTask<PatchSkiaSymbolsTask>(patchActionName, os, arch) {
            dependsOn(unzipper)
            dependsOn(linkTask)
            if (coreSymbolSources != null) {
                dependsOn(coreSymbolSources)
            }
            skiaLibs.set(nativeArchives.map { File(it) })
            symbolSourceLibs.set(coreSymbolSources ?: project.files())
            skikoBridge.set(File(bridgesLibraryPath))
            outputDir.set(patchedLibsDir)
        }.also { patchTask ->
            if (kind == SkikoModuleKind.CORE) {
                configureNativeSymbolSourcesElements(os, arch, isUikitSim, nativeArchives + bridgesLibraryPath, patchTask)
            }
        }
    } else {
        linkTask
    }

    hideSkiaSymbols.configure {
        dependsOn(unzipper)
        dependsOn(compilationDependency)
    }

    target.compilations.all {
        compileTaskProvider.configure {
            dependsOn(hideSkiaSymbols)
        }
    }
}


// =====================================================================
// MARK: Route 1a — Kotlin/Native Windows (mingwX64) via a DLL-backed Skia
// =====================================================================
// Unlike the mac/linux native path (which -include-binary's static Skia + the
// bridge archive INTO the K/N binary), Windows links skiko + Skia into one
// MSVC-ABI DLL (skiko-windows-x64.dll) exporting the flat org_jetbrains_skia_*
// C symbols, generates a GNU import library (dlltool), and points the K/N
// cinterop linkerOpts at it. Only the flat extern "C" surface crosses to K/N,
// which sidesteps the MSVC<->GNU C++ ABI wall and KT-65671 (no C++ static
// archive enters the K/N link graph).
fun SkikoProjectContext.configureWindowsNativeTarget(
    arch: Arch,
    target: KotlinNativeTarget
) = with(this.project) {
    val os = OS.Windows
    target.generateVersion(os, arch, skiko)

    val targetString = "${os.id}-${arch.id}"
    val unzipper = registerOrGetSkiaDirProvider(os, arch, isUikitSim = false)
    val skiaBinDir = "${unzipper.get().absolutePath}/out/${buildType.id}-$targetString"
    // Windows registers only TargetEnv.JVM (OS.validEnvs), and the native DLL
    // links the identical MSVC-ABI Skia .libs as the JVM DLL, so reuse JVM env.
    val resolvedBinaryInputs = resolveBinaryInputs(os, arch, TargetEnv.JVM, skiaBinDir)

    val dllOutputName = "$libBaseName-$targetString.dll"
    val importLibName = "lib$libBaseName-$targetString.dll.a"
    val importLibDir = layout.buildDirectory.dir("nativeBridges/importLib/$targetString").get().asFile

    // 1. Compile the nativeJsMain/cpp bridge with clang-cl (dllexport'd).
    val compileTask = compileNativeBridgesTask(os, arch, isUikitSim = false)

    // 2. Link skiko-windows-x64.dll with lld-link against the prebuilt Skia libs.
    val linkTask = project.registerSkikoTask<LinkSkikoTask>("linkNativeBridgesDll", os, arch) {
        dependsOn(unzipper, compileTask)
        libFiles = project.files(resolvedBinaryInputs.staticArchivePaths.distinct())
        objectFiles = project.fileTree(compileTask.map { it.outDir.get() }) { include("**/*.o") }
        libDirs.set(windowsSdkPaths.libDirs.toList())
        libOutputFileName.set(dllOutputName)
        buildTargetOS.set(os)
        buildSuffix.set("native")
        buildTargetArch.set(arch)
        buildVariant.set(buildType)
        linker.set(linkerForTarget(os, arch))
        flags.set(mutableListOf<String>().apply {
            addAll(buildType.winLinkerFlags)
            addAll(listOf(
                "/NOLOGO", "/DLL", "/ignore:4217",
                "Advapi32.lib", "gdi32.lib", "Dwmapi.lib", "ole32.lib",
                "Propsys.lib", "shcore.lib", "Shlwapi.lib", "user32.lib", "opengl32.lib",
                // Skia m151+ partition_alloc calls timeGetTime (winmm) - same as
                // upstream's JVM Windows link in createLinkJvmBindings.
                "winmm.lib",
                // Skia Direct3D backend (SK_DIRECT3D): D3D12SerializeRootSignature / D3DCompile.
                "d3d12.lib", "d3dcompiler.lib", "dxgi.lib",
                // ICU locale fns skiko's Kotlin binds directly via @SymbolName
                // (Actuals.native.kt). They live inside the DLL (bundled ICU) but
                // aren't dllexport'd, so force-export them for the K/N import lib.
                "/EXPORT:uloc_getDefault_skiko", "/EXPORT:uloc_toLanguageTag_skiko"
            ))
            addAll(resolvedBinaryInputs.dynamicLibNames.map { "$it.lib" })
            addAll(resolvedBinaryInputs.linkFlags)
        })
    }

    // 3. Generate a GNU import library from the DLL's export table
    //    (dumpbin -> .def -> dlltool) so the K/N mingw linker can resolve symbols.
    val dumpbinPath = windowsSdkPaths.dumpbin.absolutePath
    val genImportLib = project.registerSkikoTask<DefaultTask>("generateNativeImportLib", os, arch) {
        dependsOn(linkTask)
        val dllProvider = linkTask.map { it.outDir.get().asFile.resolve(dllOutputName) }
        inputs.files(dllProvider)
        outputs.dir(importLibDir)
        doLast {
            val dll = dllProvider.get()
            importLibDir.mkdirs()
            val exports = ProcessBuilder(dumpbinPath, "/EXPORTS", dll.absolutePath)
                .redirectErrorStream(true).start()
                .inputStream.bufferedReader().readText()
            val names = exports.lineSequence().mapNotNull { line ->
                val t = line.trim().split(Regex("\\s+"))
                if (t.size >= 4 && t[0].toIntOrNull() != null && t[1].matches(Regex("[0-9A-Fa-f]+"))) t[3] else null
            }.filter { it.isNotBlank() }.toList()
            check(names.isNotEmpty()) { "No exports parsed from $dll via dumpbin" }
            val def = importLibDir.resolve("$libBaseName-$targetString.def")
            def.writeText("LIBRARY $dllOutputName\nEXPORTS\n${names.joinToString("\n")}\n")
            val importLib = importLibDir.resolve(importLibName)
            // Prefer llvm-dlltool (ships with LLVM, always alongside clang-cl /
            // lld-link, incl. CI runners); fall back to GNU dlltool.
            val candidates = listOf(
                listOf("llvm-dlltool", "-m", "i386:x86-64", "-d", def.absolutePath, "-D", dllOutputName, "-l", importLib.absolutePath),
                listOf("dlltool", "-d", def.absolutePath, "-D", dllOutputName, "-l", importLib.absolutePath),
            )
            var made = false
            var lastErr = ""
            for (cmd in candidates) {
                try {
                    val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
                    val toolOut = p.inputStream.bufferedReader().readText()
                    if (p.waitFor() == 0) { made = true; break }
                    lastErr = "${cmd.first()}: $toolOut"
                } catch (e: java.io.IOException) {
                    lastErr = "${cmd.first()} not found: ${e.message}"
                }
            }
            check(made) { "import-lib generation failed. $lastErr" }
            logger.lifecycle("Route 1a: generated ${importLib.absolutePath} (${names.size} exports) + $dllOutputName")
        }
    }

    // 4. Embed the import library INTO the klib via -include-binary (exactly how
    //    the mac/linux legs embed their static Skia archives). The import-lib
    //    CONTENT travels inside the klib, so the PUBLISHED artifact is portable
    //    (no absolute path baked in). The consumer's link extracts + links it;
    //    only skiko-<target>.dll is needed at RUNTIME (published below).
    val importLibPath = importLibDir.resolve(importLibName).absolutePath
    target.binaries.all {
        freeCompilerArgs += listOf("-include-binary", importLibPath)
    }
    target.compilations.all {
        compilerOptions.configure {
            freeCompilerArgs.addAll(listOf("-include-binary", importLibPath))
        }
        compileTaskProvider.configure { dependsOn(genImportLib) }
    }

    // 5. Publish the runtime DLL as an artifact on the mingwX64 publication
    //    (classifier=windows-x64, ext=dll) so consumers can resolve it and ship
    //    it next to their executable.
    val dllProvider = linkTask.map { it.outDir.get().asFile.resolve(dllOutputName) }
    val publicationName = target.name
    project.pluginManager.withPlugin("maven-publish") {
        val publishing = project.extensions.getByType(PublishingExtension::class.java)
        publishing.publications.withType(MavenPublication::class.java).configureEach {
            if (name == publicationName) {
                artifact(dllProvider) {
                    classifier = "windows-x64"
                    extension = "dll"
                    builtBy(linkTask)
                }
            }
        }
    }
}

fun KotlinMultiplatformExtension.configureIOSTestsWithMetal(project: Project) {
    val metalTestTargets = listOf("iosX64", "iosSimulatorArm64")
    metalTestTargets.forEach { target: String ->
        if (targets.names.contains(target)) {
            val testBinary = targets.getByName<KotlinNativeTarget>(target).binaries.getTest("DEBUG")
            project.tasks.register(target + "TestWithMetal") {
                dependsOn(testBinary.linkTaskProvider)
                doLast {
                    val simulatorIdPropertyKey = "skiko.iosSimulatorUUID"
                    val simulatorId = project.findProperty(simulatorIdPropertyKey)?.toString()
                        ?: error("Property '$simulatorIdPropertyKey' not found. Pass it with -P$simulatorIdPropertyKey=...")

                    project.providers.exec { commandLine("xcrun", "simctl", "boot", simulatorId) }
                    try {
                        project.providers.exec { commandLine("xcrun", "simctl", "spawn", simulatorId, testBinary.outputFile) }
                    } finally {
                        project.providers.exec { commandLine("xcrun", "simctl", "shutdown", simulatorId) }
                    }
                }
            }
        }
    }
}
