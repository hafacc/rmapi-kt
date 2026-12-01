import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import com.android.build.api.variant.KotlinMultiplatformAndroidComponentsExtension
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.StringReader
import java.util.Properties
import javax.inject.Inject

// rmapi-kt: the Rust core through uniffi, as one Kotlin Multiplatform library for the JVM and
// Android. ../ffi is built with cargo and its Kotlin generated from the host library, all of it
// internal; the public API in commonMain wraps it. The Android target is an AAR carrying the
// core cross-compiled with cargo-ndk for each ABI. The JVM target is a jar with no native
// library, which its tests and benchmarks run against the host library just built. JitPack
// builds and serves it from a tag, with jitpack/build.sh. The fake cloud of ../ffi/testing is a
// library of its own, built here too and shipped only by ../testing.
plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("io.gitlab.arturbosch.detekt")
    id("org.jetbrains.dokka")
    id("com.vanniktech.maven.publish")
}

// JitPack serves the modules of hafacc/rmapi-kt under this group; jitpack/build.sh passes the
// tag as the version, so the POMs agree with it
group = "com.github.hafacc.rmapi-kt"
version = providers.gradleProperty("jitpackVersion").orElse(providers.gradleProperty("rmapi.version")).get()

repositories {
    google()
    mavenCentral()
}

// the rmapi monorepo this is a submodule of, whose testdata/ holds the shared fixtures
val repositoryDir: File = rootProject.file("..")
// the uniffi bindings, a cargo workspace of their own
val ffiDir: File = rootProject.file("ffi")
val cargoSources = files(
    fileTree(ffiDir.resolve("src")),
    fileTree(ffiDir.resolve("testing/src")),
    ffiDir.resolve("Cargo.toml"),
    ffiDir.resolve("testing/Cargo.toml"),
    ffiDir.resolve("Cargo.lock"),
)

// The Android target cross-compiles the Rust core with cargo-ndk, so it is part of the build
// only where the NDK it pins is installed; -Prmapi.android=false leaves it out even then. The
// SDK is looked for where the Android Gradle plugin looks for it.
val androidSdk: File? = run {
    val local = Properties()
    providers.fileContents(rootProject.layout.projectDirectory.file("local.properties")).asText.orNull
        ?.let { local.load(StringReader(it)) }
    listOfNotNull(
        local.getProperty("sdk.dir"),
        providers.environmentVariable("ANDROID_HOME").orNull,
        providers.environmentVariable("ANDROID_SDK_ROOT").orNull,
    ).map(::File).firstOrNull { it.isDirectory }
}
val ndkDir: File? = androidSdk?.resolve("ndk/" + providers.gradleProperty("rmapi.ndkVersion").get())
val androidWanted = providers.gradleProperty("rmapi.android").orNull != "false"
val androidTarget = androidWanted && ndkDir?.isDirectory == true

// "debug" by default, which builds in seconds; -Prmapi.cargoProfile=release for a real one
val hostCargoProfile: String = providers.gradleProperty("rmapi.cargoProfile").getOrElse("debug")
// where cargo puts what it builds: CARGO_TARGET_DIR when set, as when sharing one with other checkouts
val cargoTargetDir: File = providers.environmentVariable("CARGO_TARGET_DIR").orNull?.let(::File)
    ?: ffiDir.resolve("target")
val hostLibrary: File = cargoTargetDir.resolve("$hostCargoProfile/" + System.mapLibraryName("rmapi_ffi"))
val hostTestingLibrary: File = cargoTargetDir.resolve("$hostCargoProfile/" + System.mapLibraryName("rmapi_ffi_testing"))

// JNA's name for this machine (com.sun.jna.Platform.RESOURCE_PREFIX), for the desktops Rust
// builds on
val hostResourcePrefix: String = run {
    val osName = System.getProperty("os.name")
    val os = when {
        osName.startsWith("Mac") -> "darwin"
        osName.startsWith("Windows") -> "win32"
        else -> osName.lowercase()
    }
    val arch = when (val osArch = System.getProperty("os.arch")) {
        "amd64", "x86_64" -> "x86-64"
        else -> osArch
    }
    "$os-$arch"
}

/** Generates the Kotlin bindings from a built library, in uniffi's library mode. */
abstract class GenerateBindings @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:Internal
    abstract val workspace: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val library: RegularFileProperty

    // the crate of the library whose exports these are: rmapi_ffi, or rmapi_ffi_testing
    @get:Input
    abstract val crate: Property<String>

    // whether the bindings' async calls are moved off the caller's thread by Async.kt
    @get:Input
    abstract val callsAsyncOffCaller: Property<Boolean>

    // read by uniffi-bindgen itself, from beside the crate; an input so a change regenerates
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val crateConfig: RegularFileProperty

    // the generator is built with the library's profile, so it reuses what that build compiled
    @get:Input
    abstract val cargoProfile: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        exec.exec {
            workingDir = workspace.get().asFile
            commandLine(
                "cargo", "run", "--locked", "-q", "-p", "rmapi-ffi", "--features", "bindgen",
                "--profile", cargoProfile.get().let { if (it == "debug") "dev" else it },
                "--bin", "uniffi-bindgen", "--",
                "generate", "--library", library.get().asFile.absolutePath, "--crate", crate.get(),
                "--language", "kotlin", "--out-dir", out.absolutePath, "--no-format",
            )
        }
        val bindings = out.walk().filter { it.isFile && it.extension == "kt" }.toList()
        // The bindings poll a future of the core's on the caller's thread. Their one function
        // that does is renamed, and Async.kt takes its name to move every call off that thread.
        val declared = "suspend fun<T, F, E: kotlin.Exception> uniffiRustCallAsync("
        val renamed = if (callsAsyncOffCaller.get()) declared.replace("Async(", "AsyncOnCaller(") else declared
        val declaring = bindings.filter { declared in it.readText() }
        val declaredOnce = declaring.size == 1 && declaring.single().readText().split(declared).size == 2
        check(!callsAsyncOffCaller.get() || declaredOnce) {
            "the bindings declare uniffiRustCallAsync other than once, or not as Async.kt expects"
        }
        // Every top-level declaration is made internal: the public API wraps the bindings.
        val topLevel = Regex(
            "^(public |internal |private )?((?:open |data |sealed |enum |abstract |value |inline |annotation |suspend )*)" +
                "(class|interface|object|fun|val|var|typealias)\\b",
        )
        // An exported function follows the end of its doc comment or its @Throws on one line,
        // or, when async, stands on a line of its own behind five spaces.
        val exported = Regex("^(\\s*(?:\\*/|@Throws\\([^)]*\\)) | {5})((?:suspend )?fun )")
        // The doc comments are the rustdoc, whose links name Rust items that dokka cannot find.
        val rustLink = Regex("\\[(`[^`\\]]+`)\\](?!\\()")
        val docLine = Regex("^\\s*\\*(?!/)")
        bindings.forEach { file ->
            val lines = file.readText().replace(declared, renamed).lines()
            file.writeText(
                lines.joinToString("\n") { line ->
                    val match = topLevel.find(line)
                    when {
                        docLine.containsMatchIn(line) -> rustLink.replace(line, "$1")
                        match == null -> exported.replace(line, "$1internal $2")
                        match.groupValues[1] == "private " -> line
                        else -> "internal " + line.removePrefix(match.groupValues[1])
                    }
                },
            )
        }
    }
}

/** Cross-compiles the uniffi bindings for each ABI with cargo-ndk, and strips the copies it ships. */
abstract class CargoNdk @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:Internal
    abstract val workspace: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    // the cargo package to build: rmapi-ffi, or rmapi-ffi-testing
    @get:Input
    abstract val cargoPackage: Property<String>

    @get:Input
    abstract val abis: ListProperty<String>

    @get:Input
    abstract val profile: Property<String>

    @get:Input
    abstract val platform: Property<Int>

    @get:Input
    abstract val ndkPath: Property<String>

    /** as cargo built them, symbol table included */
    @get:OutputDirectory
    abstract val unstripped: DirectoryProperty

    /** per ABI, what the AAR ships */
    @get:OutputDirectory
    abstract val jniLibs: DirectoryProperty

    @TaskAction
    fun build() {
        val ndk = File(ndkPath.get())
        val out = unstripped.get().asFile
        out.deleteRecursively()
        exec.exec {
            workingDir = workspace.get().asFile
            environment("ANDROID_NDK_HOME", ndk.absolutePath)
            commandLine(
                listOf("cargo", "ndk", "--platform", platform.get().toString()) +
                    abis.get().flatMap { listOf("--target", it) } +
                    listOf(
                        "--output-dir", out.absolutePath,
                        "build", "--locked", "-p", cargoPackage.get(), "--profile", profile.get(),
                    ),
            )
        }
        val strip = ndk.resolve("toolchains/llvm/prebuilt").listFiles().orEmpty()
            .map { it.resolve("bin/llvm-strip") }
            .single { it.canExecute() }
        val shipped = jniLibs.get().asFile
        shipped.deleteRecursively()
        out.walk().filter { it.isFile && it.extension == "so" }.forEach { built ->
            val target = shipped.resolve(built.relativeTo(out).path)
            target.parentFile.mkdirs()
            exec.exec {
                commandLine(strip.absolutePath, "--strip-unneeded", "-o", target.absolutePath, built.absolutePath)
            }
        }
    }
}

// each library is built by itself, so cargo does not merge the fake cloud's features into the core's
fun registerCargoBuild(name: String, cargoPackage: String, built: File, what: String) =
    tasks.register<Exec>(name) {
        description = "Builds the host library of $what with cargo."
        workingDir = ffiDir
        val profileFlag = if (hostCargoProfile == "debug") emptyList() else listOf("--profile", hostCargoProfile)
        commandLine(listOf("cargo", "build", "--locked", "-p", cargoPackage) + profileFlag)
        inputs.files(cargoSources).withPathSensitivity(PathSensitivity.RELATIVE)
        outputs.file(built)
    }

val cargoBuild = registerCargoBuild("cargoBuild", "rmapi-ffi", hostLibrary, "the uniffi bindings")
val cargoBuildTesting = registerCargoBuild(
    "cargoBuildTesting",
    "rmapi-ffi-testing",
    hostTestingLibrary,
    "the fake cloud's bindings",
)

val generateBindings = tasks.register<GenerateBindings>("generateBindings") {
    description = "Generates the Kotlin bindings from the host library."
    dependsOn(cargoBuild)
    workspace.set(ffiDir)
    library.set(hostLibrary)
    crate.set("rmapi_ffi")
    callsAsyncOffCaller.set(true)
    crateConfig.set(ffiDir.resolve("uniffi.toml"))
    cargoProfile.set(hostCargoProfile)
    outputDir.set(layout.buildDirectory.dir("generated/uniffi"))
}

// rmapi-kt-testing's bindings, to the fake cloud's own library; ../testing compiles them
tasks.register<GenerateBindings>("generateTestingBindings") {
    description = "Generates the Kotlin bindings of the fake cloud from its host library."
    dependsOn(cargoBuildTesting)
    workspace.set(ffiDir)
    library.set(hostTestingLibrary)
    crate.set("rmapi_ffi_testing")
    callsAsyncOffCaller.set(false)
    crateConfig.set(ffiDir.resolve("testing/uniffi.toml"))
    cargoProfile.set(hostCargoProfile)
    outputDir.set(layout.buildDirectory.dir("generated/uniffi-testing"))
}

// both libraries, for the JVM tests, which run rmapi-kt-testing too
val packHostLibrary = tasks.register<Sync>("packHostLibrary") {
    description = "Lays out the host libraries under JNA's resource prefix for this machine."
    from(files(cargoBuild, cargoBuildTesting)) {
        into(hostResourcePrefix)
    }
    into(layout.buildDirectory.dir("generated/jvmNatives"))
}

kotlin {
    explicitApi()

    compilerOptions {
        allWarningsAsErrors.set(true)
    }

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
            freeCompilerArgs.add("-Xstring-concat=inline")
        }
    }

    sourceSets {
        commonMain {
            kotlin.srcDir(generateBindings)
            dependencies {
                // api: the generated bindings suspend through coroutines
                api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
                api("com.squareup.okhttp3:okhttp:5.5.1")
                api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
                implementation("com.squareup.okhttp3:okhttp-coroutines:5.5.1")
            }
        }
        jvmMain {
            dependencies {
                // api, here and on Android: the generated bindings are loaded through JNA
                api("net.java.dev.jna:jna:5.19.1")
            }
        }
        jvmTest {
            // the benchmarks, shared with the device's; run by jvmBench, never by jvmTest
            kotlin.srcDir("src/benchShared/kotlin")
            // on the tests' classpath only, where JNA finds it: the published jar has none
            resources.srcDir(packHostLibrary)
        }
        jvmTest.dependencies {
            implementation(kotlin("test"))
            implementation(project(":testing"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
            implementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
        }
    }
}

// Opt-in benchmarks of the client and the page codec, each scenario in a JVM of its own, over
// the fake cloud's sample account with the real pages under testdata/private/pages, or under
// -Prmapi.benchPages=<dir>:
// ./gradlew :lib:jvmBench -Prmapi.cargoProfile=release [-Prmapi.benchOnly=<prefix>]
// Of the client and the library over the simulated network of ../bench/network.json, its
// notebooks drawn from testdata/rm, counting the calls the core makes into Kotlin and failing
// on a request count other than the file's:
// ./gradlew :lib:jvmNetBench -Prmapi.cargoProfile=release [-Prmapi.benchOnly=<prefix>]
// And of open pages and listings, which draw their own pages:
// ./gradlew :lib:jvmPageBench -Prmapi.cargoProfile=release [-Prmapi.benchOnly=<prefix>]
val jvmTestCompilation = kotlin.jvm().compilations.getByName("test")
val benchPages: String = providers.gradleProperty("rmapi.benchPages")
    .getOrElse(repositoryDir.resolve("testdata/private/pages").absolutePath)
mapOf("jvmBench" to "all", "jvmNetBench" to "net", "jvmPageBench" to "pages").forEach { (task, mode) ->
    tasks.register<JavaExec>(task) {
        description = when (mode) {
            "all" -> "Benchmarks the client and the page codec on the JVM."
            "net" -> "Benchmarks the client and the library over a simulated network on the JVM."
            else -> "Benchmarks open pages and listings on the JVM."
        }
        classpath = files(jvmTestCompilation.output.allOutputs, jvmTestCompilation.runtimeDependencyFiles)
        mainClass.set("cc.hafa.rmapikt.bench.BenchMainKt")
        val out = layout.buildDirectory.file(if (mode == "all") "bench/jvm.json" else "bench/$mode.json").get().asFile
        jvmArgs(
            "-Xmx2g",
            "-Drmapi.testdata.private=$benchPages",
            "-Drmapi.benchNetwork=" + repositoryDir.resolve("bench/network.json").absolutePath,
            "-Drmapi.testdata.rm=" + repositoryDir.resolve("testdata/rm").absolutePath,
        )
        // -Prmapi.benchJfr=<dir> records each scenario's JVM with Flight Recorder into <dir>
        providers.gradleProperty("rmapi.benchJfr").orNull?.let { jvmArgs("-Drmapi.benchJfr=$it") }
        args(mode, out.absolutePath, providers.gradleProperty("rmapi.benchOnly").getOrElse(""))
        outputs.upToDateWhen { false }
    }
}

tasks.named<Test>("jvmTest") {
    useJUnitPlatform()
    val testdata = repositoryDir.resolve("testdata")
    inputs.dir(testdata.resolve("rm")).withPropertyName("testdata").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("rmapi.testdata.rm", testdata.resolve("rm").absolutePath)
    inputs.dir(testdata.resolve("views")).withPropertyName("views").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("rmapi.testdata.views", testdata.resolve("views").absolutePath)
    inputs.dir(rootProject.file("testdata/files")).withPropertyName("files").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("rmapi.testdata.files", rootProject.file("testdata/files").absolutePath)
    // real pages, gitignored; the tests over them skip when the directory is absent
    systemProperty("rmapi.testdata.private", testdata.resolve("private/pages").absolutePath)
    // RealAccountTest reads the real account only when asked, and never counts as up to date then
    providers.gradleProperty("rmapi.real").orNull?.let { real ->
        systemProperty("rmapi.real", real)
        outputs.upToDateWhen { false }
    }
    providers.gradleProperty("rmapi.real.maxRequests").orNull?.let { systemProperty("rmapi.real.maxRequests", it) }
}

if (androidTarget) {
    apply(plugin = "com.android.kotlin.multiplatform.library")
    // the Android target's lint, which the multiplatform plugin leaves to this one
    apply(plugin = "com.android.lint")

    val minSdkVersion = 35
    // the two 64-bit ABIs, which are every device and emulator at this floor;
    // -Prmapi.abis=arm64-v8a,armeabi-v7a,x86_64,x86 (comma separated) for others
    val abiList: List<String> = providers.gradleProperty("rmapi.abis")
        .getOrElse("arm64-v8a,x86_64")
        .split(",")
        .map(String::trim)

    fun registerCargoNdk(name: String, crate: String, what: String) = tasks.register<CargoNdk>(name) {
        description = "Cross-compiles $what for each Android ABI with cargo-ndk."
        workspace.set(ffiDir)
        sources.from(cargoSources)
        cargoPackage.set(crate)
        abis.set(abiList)
        // the bindings' size-optimized profile; -Prmapi.androidCargoProfile=dev for a quick one
        profile.set(providers.gradleProperty("rmapi.androidCargoProfile").orElse("android-release"))
        platform.set(minSdkVersion)
        ndkPath.set(checkNotNull(ndkDir).absolutePath)
        unstripped.set(layout.buildDirectory.dir("$name/unstripped"))
        jniLibs.set(layout.buildDirectory.dir("$name/jniLibs"))
    }

    val cargoNdk = registerCargoNdk("cargoNdk", "rmapi-ffi", "the uniffi bindings")
    val cargoNdkTesting = registerCargoNdk("cargoNdkTesting", "rmapi-ffi-testing", "the fake cloud's bindings")

    // the fake cloud's library for each ABI, where Android takes a jar's native libraries
    // from: ../testing, a jar, puts it in its resources
    tasks.register<Sync>("packAndroidTestingLibraries") {
        description = "Lays out the fake cloud's Android libraries as a jar carries them."
        from(cargoNdkTesting.flatMap { it.jniLibs }) {
            into("lib")
        }
        into(layout.buildDirectory.dir("generated/androidTestingNatives"))
    }

    kotlin {
        extensions.configure<KotlinMultiplatformAndroidLibraryTarget>("android") {
            namespace = "cc.hafa.rmapikt"
            // okhttp-android 5.5 requires 37 of whatever compiles against it
            compileSdk = 37
            minSdk = minSdkVersion
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_17)
            }
            optimization {
                consumerKeepRules.publish = true
                consumerKeepRules.file("consumer-rules.pro")
            }
            withDeviceTest {
                instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            }
        }

        sourceSets {
            named("androidMain") {
                dependencies {
                    // the aar carries JNA's own native library for each ABI
                    api("net.java.dev.jna:jna:5.19.1@aar")
                }
            }
            named("androidDeviceTest") {
                kotlin.srcDir("src/benchShared/kotlin")
                dependencies {
                    implementation(kotlin("test-junit"))
                    implementation(project(":testing"))
                    implementation("androidx.test:runner:1.7.0")
                    implementation("androidx.test.ext:junit:1.3.0")
                }
            }
        }
    }

    extensions.configure<KotlinMultiplatformAndroidComponentsExtension> {
        onVariants { variant ->
            variant.sources.jniLibs?.addGeneratedSourceDirectory(cargoNdk, CargoNdk::jniLibs)
        }
    }
}

// The generated bindings are uniffi's code, not this module's: linting them would report
// uniffi's style. Nor is coverage measured here, since nearly every line is generated and
// shares the wrapper's package; the Rust it calls is measured by rust-build.yml.
detekt {
    source.setFrom(
        "src/commonMain/kotlin",
        "src/jvmTest/kotlin",
        "src/androidDeviceTest/kotlin",
        "src/benchShared/kotlin",
    )
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    buildUponDefaultConfig = true
}

dokka {
    moduleName.set("rmapi-kt")
    dokkaPublications.configureEach {
        failOnWarning.set(true)
    }
}

tasks.check {
    dependsOn(tasks.named("dokkaGeneratePublicationHtml"))
}

// Published to the local Maven repository, which JitPack serves, as rmapi-kt and its Android
// variant rmapi-kt-android, the AAR. The JVM target, a jar without a native library, is for the
// tests and benchmarks only: it is not published, and its variants are taken out of rmapi-kt's
// module metadata, so a JVM consumer fails to resolve with no matching variant rather than on
// a missing rmapi-kt-jvm. The POM is filled from gradle.properties, this module's and the root's.
mavenPublishing {
    coordinates(group.toString(), "rmapi-kt", version.toString())
}

tasks.withType<AbstractPublishToMaven>().configureEach {
    onlyIf("the JVM target is not published") { publication.name != "jvm" }
}

tasks.withType<GenerateModuleMetadata>().matching { it.name.contains("KotlinMultiplatform") }.configureEach {
    doLast {
        val file = outputFile.get().asFile
        @Suppress("UNCHECKED_CAST")
        val module = JsonSlurper().parse(file) as MutableMap<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val variants = module["variants"] as List<Map<String, Any?>>
        module["variants"] = variants.filterNot { variant ->
            (variant["available-at"] as? Map<*, *>)?.get("module") == "rmapi-kt-jvm"
        }
        file.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(module)) + "\n")
    }
}

// The Android module metadata loses the @aar of the JNA dependency, which then resolves to the
// desktop jar, with no native library for Android; JitPack rewrites the metadata, so a patch
// to it is dropped too. Without the metadata, Gradle reads the POM, which keeps the aar type
tasks.withType<GenerateModuleMetadata>().matching { it.name.contains("AndroidPublication") }.configureEach {
    enabled = false
}

tasks.withType<GenerateMavenPom>().matching { it.name.contains("AndroidPublication") }.configureEach {
    doLast {
        val pom = destination.readText()
        check(Regex("<artifactId>jna</artifactId>\\s*<version>[^<]*</version>\\s*<type>aar</type>").containsMatchIn(pom)) {
            "the Android POM does not point JNA at its aar"
        }
    }
}
