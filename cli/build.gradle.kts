import dev.sebastiano.spectre.build.CliRoastNativePackagingContract
import dev.sebastiano.spectre.build.CreateCliRuntimeImage
import dev.sebastiano.spectre.build.FilterCliShadowJarNatives
import dev.sebastiano.spectre.build.PatchStartScripts
import dev.sebastiano.spectre.build.VerifyCliDistributionZip
import dev.sebastiano.spectre.build.VerifyCliRuntimeImage
import dev.sebastiano.spectre.build.VerifyCliShadowJar
import dev.sebastiano.spectre.build.VerifyRoastCliDistribution
import dev.sebastiano.spectre.build.VerifyRoastCliNativeLayout
import dev.sebastiano.spectre.build.downloadWithRetries
import io.github.fourlastor.construo.Target
import io.github.fourlastor.construo.task.DownloadTask as ConstruoDownloadTask
import io.github.fourlastor.construo.task.PackageTask
import io.github.fourlastor.construo.task.jvm.CreateRuntimeImageTask as ConstruoCreateRuntimeImageTask
import io.github.fourlastor.construo.task.jvm.RoastTask
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.application.CreateStartScripts
import org.gradle.api.tasks.bundling.Zip
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.jvm.toolchain.JvmVendorSpec
import org.gradle.process.CommandLineArgumentProvider
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    application
    id("io.github.fourlastor.construo") version "2.1.0"
    alias(libs.plugins.detekt)
    alias(libs.plugins.ktfmt)
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.shadow)
}

application {
    applicationName = "spectre"
    // Packaged launches enter through the dependency-free bootstrap, which execs the real
    // CLI (SpectreCliKt) in a child JVM. On JDK 25+ that child uses a trained Leyden AOT
    // cache when one matches this jar, and the first run trains it; JDK 21-24 run it
    // uncached. See
    // cli/src/main/java/dev/sebastiano/spectre/cli/bootstrap/SpectreBootstrap.java.
    mainClass = "dev.sebastiano.spectre.cli.bootstrap.SpectreBootstrap"
}

val javaToolchains = extensions.getByType<JavaToolchainService>()

// The bundled runtime is Temurin by design (see temurinJdkUrl: the per-target JDKs the
// images are built from, and the Leyden cache, are only ever trained and verified
// against Eclipse Adoptium builds). Pin the vendor on every JDK 25 toolchain request:
// an unpinned request silently resolves to whatever 25 happens to be installed (a
// locally installed JBR was caught producing the shipped runtime image on dev
// machines), and an AOT cache trained on one vendor's build is not valid on another's.
val cliJlinkToolchain =
    javaToolchains
        .launcherFor {
            languageVersion.set(JavaLanguageVersion.of(25))
            vendor.set(JvmVendorSpec.ADOPTIUM)
        }
        .map { launcher -> launcher.metadata.installationPath }
val cliJava25Launcher = javaToolchains.launcherFor {
    languageVersion.set(JavaLanguageVersion.of(25))
    vendor.set(JvmVendorSpec.ADOPTIUM)
}
// The CLI's minimum runtime: the packaged jar must also start and serve MCP on JDK 21.
val cliJava21Launcher = javaToolchains.launcherFor {
    languageVersion.set(JavaLanguageVersion.of(21))
}

// Construo runs the host jlink against each downloaded target JDK's jmods and then packages
// Roast with that real target JVM. That preserves Spectre's attach/instrumentation support,
// which a GraalVM native image cannot provide.
construo {
    name.set("spectre")
    humanName.set("Spectre")
    mainClass.set(application.mainClass)
    jarTask.set("shadowJar")
    outputDir.set(layout.buildDirectory.dir("construo/distributions"))
    zipFolder.set("spectre-cli-${project.version}")
    jdkRoot.set(cliJlinkToolchain)

    jlink { modules.addAll("jdk.attach", "jdk.unsupported") }

    // Spectre's Roast bundle is a command-line tool, not a macOS UI application. Running its
    // JVM on the first thread blocks command invocation before the CLI can process its args.
    roast {
        runOnFirstThread.set(false)
        // The frontend runs G1 (SpectreBootstrap pins it on the child JVM): JDK 25's
        // Leyden AOT cache does not support ZGC, so the launcher must not add
        // -XX:+UseZGC to the bootstrap JVM either.
        useZgc.set(false)
        // These flags land on the bootstrap JVM only (Roast creates it via JNI; the real
        // CLI runs in a child JVM the bootstrap execs without them): keep that throwaway
        // JVM as cheap to start and fork as possible.
        vmArgs.addAll("-XX:TieredStopAtLevel=1", "-Xmx64m")
    }

    targets {
        create<Target.Linux>("linuxX64") {
            architecture.set(Target.Architecture.X86_64)
            jdkUrl.set(temurinJdkUrl("x64", "linux", "tar.gz"))
        }
        create<Target.Linux>("linuxArm64") {
            architecture.set(Target.Architecture.AARCH64)
            jdkUrl.set(temurinJdkUrl("aarch64", "linux", "tar.gz"))
        }
        create<Target.MacOs>("macosX64") {
            architecture.set(Target.Architecture.X86_64)
            jdkUrl.set(temurinJdkUrl("x64", "mac", "tar.gz"))
            identifier.set("dev.sebastiano.spectre")
            buildNumber.set(project.version.toString())
            versionNumber.set(project.version.toString())
        }
        create<Target.MacOs>("macosArm64") {
            architecture.set(Target.Architecture.AARCH64)
            jdkUrl.set(temurinJdkUrl("aarch64", "mac", "tar.gz"))
            identifier.set("dev.sebastiano.spectre")
            buildNumber.set(project.version.toString())
            versionNumber.set(project.version.toString())
        }
        create<Target.Windows>("windowsX64") {
            architecture.set(Target.Architecture.X86_64)
            jdkUrl.set(temurinJdkUrl("x64", "windows", "zip"))
            useConsole.set(true)
        }
    }
}

// Construo 2.1.0 scans the unzipped JDK when serializing the configuration cache. The archive
// root is stable for our pinned Temurin release, so use a static input directory that Gradle can
// serialize and that the unzip task creates before jlink runs.
tasks.named<ConstruoCreateRuntimeImageTask>("createRuntimeImageLinuxX64") {
    targetJdkRoot.set(targetJdkHome("linuxX64"))
}

tasks.named<ConstruoCreateRuntimeImageTask>("createRuntimeImageLinuxArm64") {
    targetJdkRoot.set(targetJdkHome("linuxArm64"))
}

tasks.named<ConstruoCreateRuntimeImageTask>("createRuntimeImageMacosX64") {
    targetJdkRoot.set(targetJdkHome("macosX64", macBundle = true))
}

tasks.named<ConstruoCreateRuntimeImageTask>("createRuntimeImageMacosArm64") {
    targetJdkRoot.set(targetJdkHome("macosArm64", macBundle = true))
}

tasks.named<ConstruoCreateRuntimeImageTask>("createRuntimeImageWindowsX64") {
    targetJdkRoot.set(targetJdkHome("windowsX64"))
}

// Construo downloads the target JDKs and Roast from GitHub releases with a default HTTP client:
// 10 s timeouts and no retry. Those large downloads stall past that on CI runners, so replace the
// action with one that uses longer timeouts and retries.
tasks.withType<ConstruoDownloadTask>().configureEach {
    val source = src
    val destination = dest
    actions.clear()
    doLast { downloadWithRetries(url = source.get(), dest = destination.get().asFile) }
}

// Construo strips native commands from its jlink image. Spectre must retain the `java` launcher:
// the foreground Roast process starts a separate daemon JVM for attach-capable commands.
preserveRuntimeJavaLauncher("linuxX64")

preserveRuntimeJavaLauncher("linuxArm64")

preserveRuntimeJavaLauncher("macosX64", macBundle = true)

preserveRuntimeJavaLauncher("macosArm64", macBundle = true)

preserveRuntimeJavaLauncher("windowsX64")

// Keep in sync with the `construo { targets { create… } }` block above. Declared before
// wirePerTargetRoastNativeFiltering() so configuration-time iteration is non-null.
val roastPackageTargets = listOf("linuxX64", "linuxArm64", "macosX64", "macosArm64", "windowsX64")

// Each Roast target embeds a filtered copy of the multi-platform shadow jar so platform zips
// only ship that OS's recording helpers (#354). Maven recording jars stay multi-arch.
wirePerTargetRoastNativeFiltering(roastPackageTargets)

tasks.shadowJar {
    val agentRuntimeJar = project(":agent-runtime").tasks.named<Jar>("jar")
    dependsOn(agentRuntimeJar)
    archiveClassifier = "all"
    manifest { attributes["Main-Class"] = application.mainClass.get() }
    // R8 on the CLI fat jar only (#354): shrink + optimize third-party bytecode while keeping
    // human stack traces (`-dontobfuscate` + line numbers). Nested agent-runtime is copied as an
    // opaque resource below, so its reflection attach contract stays outside the shrinker.
    minimize {
        r8 {
            // Shadow defaults to shrink-only (`-dontoptimize`). Opt into optimize as the #354
            // canary; verifyCliShadowJar / MCP / daemon main must stay green. If a future R8
            // upgrade breaks canary, remove enableOptimization() rather than invent obfuscation.
            enableOptimization()
            keepRules.addAll(
                // Supportable traces; no name mangling (hard non-goal for #354).
                // Shadow already passes --no-minification unless enableObfuscation() is called.
                "-dontwarn ch.qos.logback.classic.**",
                "-keepattributes SourceFile,LineNumberTable,InnerClasses,EnclosingMethod," +
                    "RuntimeVisibleAnnotations,AnnotationDefault,Signature",
                // `java -jar` Main-Class and subprocesses launched by string class name
                // (DaemonProcessLauncher / DaemonJvmProcessDiscovery / WindowsAttachHelper).
                "-keep class dev.sebastiano.spectre.cli.bootstrap.SpectreBootstrap { " +
                    "public static void main(java.lang.String[]); }",
                "-keep class dev.sebastiano.spectre.cli.SpectreCliKt { " +
                    "public static void main(java.lang.String[]); }",
                "-keep class dev.sebastiano.spectre.cli.daemon.DaemonMainKt { " +
                    "public static void main(java.lang.String[]); }",
                "-keep class dev.sebastiano.spectre.cli.daemon.DaemonMain { *; }",
                "-keep class dev.sebastiano.spectre.agent.WindowsAttachHelper { " +
                    "public static void main(java.lang.String[]); }",
                // Clikt builds the command tree from constructed classes; keep command types and
                // their members so options/arguments and run() survive shrinking without a blanket
                // keep of every helper in the package.
                "-keep class * extends com.github.ajalt.clikt.core.CliktCommand { *; }",
                // kotlinx.serialization consumer rules ship in dependency META-INF; keep Spectre
                // serializable models that the daemon/MCP wire protocol uses by name.
                "-if @kotlinx.serialization.Serializable class dev.sebastiano.spectre.cli.**",
                "-keepclassmembers class <1> { *** Companion; }",
                "-keepclasseswithmembers class dev.sebastiano.spectre.cli.** { " +
                    "kotlinx.serialization.KSerializer serializer(...); }",
                // Compose Hot Reload (#211): only the orchestration client + core types used by
                // waitForReloadSettled / port discovery — not the full compose.reload tree.
                "-keep class org.jetbrains.compose.reload.orchestration.** { *; }",
                "-keep class org.jetbrains.compose.reload.core.** { *; }",
                "-dontwarn org.jetbrains.compose.reload.**",
                // JNA marshals Win32 handles and dispatches native methods by reflection/JNI.
                "-keep class com.sun.jna.** { *; }",
                "-keep class com.github.ajalt.mordant.terminal.terminalinterface.jna.*Lib* { *; }",
                "-keep interface dev.sebastiano.spectre.agent.launch.WindowsProcessArguments\$NtDll { *; }",
                // Ktor ServiceLoader entry verified by verifyCliShadowJar.
                "-keep class * implements io.ktor.server.config.ConfigLoader { *; }",
            )
        }
    }
    from(agentRuntimeJar.flatMap { it.archiveFile }) {
        into("spectre")
        rename { "agent-runtime.jar" }
    }
}

val patchShadowStartScripts =
    tasks.register<PatchStartScripts>("patchShadowStartScripts") {
        dependsOn(tasks.named("startShadowScripts"))
        unixScript.set(layout.buildDirectory.file("scriptsShadow/spectre"))
        windowsScript.set(layout.buildDirectory.file("scriptsShadow/spectre.bat"))
    }

tasks.named<CreateStartScripts>("startShadowScripts") {
    // The patch task intentionally modifies this task's generated output before it is zipped.
    // Regenerate it on every distribution build so a changed preflight can never reuse stale
    // launcher contents from a previous build.
    outputs.upToDateWhen { false }
}

tasks.named<Zip>("shadowDistZip") {
    archiveFileName.set("spectre-cli-${project.version}-${runtimeArchivePlatform()}.zip")
    dependsOn(patchShadowStartScripts)
    // PatchStartScripts mutates the generated launcher after Shadow has assembled its copy spec.
    // Recreate the archive so direct release builds cannot reuse an earlier unpatched ZIP.
    outputs.upToDateWhen { false }
}

val verifyCliShadowJar =
    tasks.register<VerifyCliShadowJar>("verifyCliShadowJar") {
        dependsOn(tasks.shadowJar)
        artifact.set(tasks.shadowJar.flatMap { it.archiveFile })
        // Run the jar on the JDK 25 toolchain, not the Gradle JVM: this is the runtime the
        // packaged CLI bundles, and the one that exercises the Leyden AOT cache.
        javaExecutablePath.set(
            cliJava25Launcher.map { launcher -> launcher.executablePath.asFile.path }
        )
    }

// Same checks on the CLI's minimum runtime: JDK 21 has no Leyden cache, so the bootstrap
// must launch the CLI uncached and without any JDK 25-only JVM flags.
val verifyCliShadowJarOnJdk21 =
    tasks.register<VerifyCliShadowJar>("verifyCliShadowJarOnJdk21") {
        dependsOn(tasks.shadowJar)
        artifact.set(tasks.shadowJar.flatMap { it.archiveFile })
        javaExecutablePath.set(
            cliJava21Launcher.map { launcher -> launcher.executablePath.asFile.path }
        )
    }

val cliRuntimeImage = layout.buildDirectory.dir("runtime/cli")
val jlinkBinary =
    javaToolchains
        .launcherFor {
            languageVersion.set(JavaLanguageVersion.of(25))
            vendor.set(JvmVendorSpec.ADOPTIUM)
        }
        .map { launcher ->
            launcher.metadata.installationPath.file(
                if (isWindows()) "bin/jlink.exe" else "bin/jlink"
            )
        }

val createCliRuntimeImage =
    tasks.register<CreateCliRuntimeImage>("createCliRuntimeImage") {
        description = "Creates the host jlink runtime image for the Spectre CLI bundle."
        group = "distribution"
        jlinkExecutable.set(jlinkBinary)
        runtimeImage.set(cliRuntimeImage)
        targetOperatingSystem.set(runtimeOperatingSystem())
        targetArchitecture.set(runtimeArchitecture())
    }

tasks.named<Zip>("shadowDistZip") {
    dependsOn(createCliRuntimeImage)
    from(cliRuntimeImage) {
        include("bin/**", "lib/jspawnhelper")
        into("spectre-cli-${project.version}-${runtimeArchivePlatform()}/runtime")
        filePermissions { unix("rwxr-xr-x") }
    }
    from(cliRuntimeImage) {
        exclude("bin/**", "lib/jspawnhelper")
        into("spectre-cli-${project.version}-${runtimeArchivePlatform()}/runtime")
    }
}

val verifyCliRuntimeImage =
    tasks.register<VerifyCliRuntimeImage>("verifyCliRuntimeImage") {
        dependsOn(createCliRuntimeImage)
        runtimeImage.set(cliRuntimeImage)
        artifact.set(tasks.shadowJar.flatMap { it.archiveFile })
    }

val verifyCliDistributionZip =
    tasks.register<VerifyCliDistributionZip>("verifyCliDistributionZip") {
        dependsOn(tasks.named("shadowDistZip"))
        artifact.set(tasks.named<Zip>("shadowDistZip").flatMap { it.archiveFile })
    }

val verifyRoastCliDistribution =
    tasks.register<VerifyRoastCliDistribution>("verifyRoastCliDistribution") {
        val hostTarget = hostRoastTarget()
        dependsOn(tasks.named("package${hostTarget.taskSuffix}"))
        artifact.set(
            layout.buildDirectory.file(
                "construo/distributions/${hostTarget.name}/spectre-${hostTarget.name}.zip"
            )
        )
        launcherPath.set(hostTarget.launcherPath(project.version.toString()))
        runtimeJavaPath.set(hostTarget.runtimeJavaPath(project.version.toString()))
        keepNativePrefix.set(
            CliRoastNativePackagingContract.keepNativePrefixForRoastTarget(hostTarget.name)
        )
    }

tasks.assemble { dependsOn(verifyCliShadowJar, verifyCliRuntimeImage) }

tasks.check {
    dependsOn(
        verifyCliShadowJar,
        verifyCliShadowJarOnJdk21,
        verifyCliRuntimeImage,
        verifyCliDistributionZip,
        verifyRoastCliDistribution,
    )
}

private fun isWindows(): Boolean = System.getProperty("os.name").startsWith("Windows")

private fun runtimeOperatingSystem(): String =
    when {
        isWindows() -> "Windows"
        System.getProperty("os.name").startsWith("Mac") -> "Mac OS X"
        System.getProperty("os.name").startsWith("Linux") -> "Linux"
        else -> System.getProperty("os.name")
    }

private fun runtimeArchitecture(): String =
    when (System.getProperty("os.arch")) {
        "amd64",
        "x86_64" -> "x86_64"
        "aarch64",
        "arm64" -> "aarch64"
        else -> System.getProperty("os.arch")
    }

private fun runtimeArchivePlatform(): String =
    "${runtimeArchiveOperatingSystem()}-${runtimeArchitecture()}"

private fun runtimeArchiveOperatingSystem(): String =
    when (runtimeOperatingSystem()) {
        "Mac OS X" -> "macos"
        "Windows" -> "windows"
        "Linux" -> "linux"
        else -> error("Unsupported CLI runtime operating system: ${runtimeOperatingSystem()}")
    }

private fun temurinJdkUrl(
    architecture: String,
    operatingSystem: String,
    extension: String,
): String {
    // Temurin 25 LTS pin for the bundled CLI runtime (JDK 25 enables the Leyden AOT
    // cache). Keep in sync with targetJdkHome below and verify each asset exists for
    // every Construo target before bumping.
    val version = "25.0.4.1_1"
    return ("https://github.com/adoptium/temurin25-binaries/releases/download/" +
        "jdk-25.0.4.1%2B1/OpenJDK25U-jdk_${architecture}_${operatingSystem}_hotspot_${version}.${extension}")
}

private fun targetJdkHome(target: String, macBundle: Boolean = false) =
    layout.buildDirectory.dir(
        "construo/jdk/$target/jdk-25.0.4.1+1" + if (macBundle) "/Contents/Home" else ""
    )

private fun preserveRuntimeJavaLauncher(target: String, macBundle: Boolean = false) {
    val taskSuffix = target.replaceFirstChar(Char::uppercase)
    val javaExecutable = if (target.startsWith("windows")) "java.exe" else "java"
    val createRuntimeImage =
        tasks.named<ConstruoCreateRuntimeImageTask>("createRuntimeImage$taskSuffix")
    val preserveLauncher =
        tasks.register<Copy>("preserveRuntimeJavaLauncher$taskSuffix") {
            dependsOn(createRuntimeImage)
            from(targetJdkHome(target, macBundle).map { it.file("bin/$javaExecutable") })
            into(layout.buildDirectory.dir("construo/runtime-image/cli-$target/bin"))
            filePermissions { unix("rwxr-xr-x") }
        }
    tasks.named("roast$taskSuffix") { dependsOn(preserveLauncher) }
}

/**
 * Construo uses a single [jarTask] for every Roast target. After the multi-platform shadow jar is
 * built, filter natives per OS and rewire each [RoastTask.jarFile] so package* zips never embed
 * foreign recording helpers. Each package* is finalized by a launcher-free layout verify so
 * non-host release packages fail closed on foreign natives without running the target launcher.
 */
private fun wirePerTargetRoastNativeFiltering(roastTargets: List<String>) {
    for (target in roastTargets) {
        val taskSuffix = target.replaceFirstChar(Char::uppercase)
        val keepPrefix = CliRoastNativePackagingContract.keepNativePrefixForRoastTarget(target)
        val filterTask =
            tasks.register<FilterCliShadowJarNatives>("filterShadowJarNatives$taskSuffix") {
                description =
                    "Filters the multi-platform CLI shadow jar so Roast $target keeps only $keepPrefix helpers."
                group = "distribution"
                inputJar.set(tasks.shadowJar.flatMap { it.archiveFile })
                // Keep the unfiltered shadow jar basename (`cli-$version-all.jar`). Roast copies
                // that name into the bundle and release.yml signs
                // `Contents/MacOS/cli-$RELEASE_VERSION-all.jar` on macOS — a target-suffixed
                // basename would break notarization under `set -euo pipefail`.
                outputJar.set(
                    tasks.shadowJar.flatMap { shadow ->
                        layout.buildDirectory.file(
                            "construo/filtered-jars/$target/${shadow.archiveFile.get().asFile.name}"
                        )
                    }
                )
                keepNativePrefix.set(keepPrefix)
            }
        tasks.named<RoastTask>("roast$taskSuffix") {
            dependsOn(filterTask)
            jarFile.set(filterTask.flatMap { it.outputJar })
        }
        // Per-target dest dirs so :cli:packageMacosX64 :cli:packageMacosArm64 in one
        // Gradle graph is race-free. Shared construo/distributions is an implicit
        // dependency: verifyRoastCliNativeLayoutMacosX64 reads that directory while
        // packageMacosArm64 writes it (B16 / Gradle 9).
        val packageTask = tasks.named<PackageTask>("package$taskSuffix")
        packageTask.configure {
            destinationDirectory.set(layout.buildDirectory.dir("construo/distributions/$target"))
        }
        val layoutVerify =
            tasks.register<VerifyRoastCliNativeLayout>("verifyRoastCliNativeLayout$taskSuffix") {
                description =
                    "Verifies Roast $target embeds only $keepPrefix helpers (no launcher)."
                group = "verification"
                dependsOn(packageTask)
                artifact.set(
                    layout.buildDirectory.file("construo/distributions/$target/spectre-$target.zip")
                )
                roastTargetName.set(target)
                requireAllLinuxHelpers.set(
                    providers.gradleProperty("prebuiltLinuxHelpersDir").isPresent ||
                        providers.gradleProperty("allLinuxArches").isPresent
                )
            }
        // finalizedBy so any explicit package* (release matrix, local cross-build) still runs
        // the layout gate without pulling every target into :cli:check.
        packageTask.configure { finalizedBy(layoutVerify) }
    }
}

private data class RoastTarget(
    val name: String,
    val taskSuffix: String,
    val launcherRelativePath: String,
    val javaExecutable: String = "java",
) {
    fun launcherPath(version: String): String = "spectre-cli-$version/$launcherRelativePath"

    fun runtimeJavaPath(version: String): String =
        listOfNotNull(
                "spectre-cli-$version",
                launcherRelativePath.substringBeforeLast('/', missingDelimiterValue = "").ifBlank {
                    null
                },
                "runtime",
                "bin",
                javaExecutable,
            )
            .joinToString("/")
}

private fun hostRoastTarget(): RoastTarget =
    when (runtimeArchivePlatform()) {
        "linux-x86_64" -> RoastTarget("linuxX64", "LinuxX64", "spectre")
        "linux-aarch64" -> RoastTarget("linuxArm64", "LinuxArm64", "spectre")
        "macos-x86_64" -> RoastTarget("macosX64", "MacosX64", "Spectre.app/Contents/MacOS/spectre")
        "macos-aarch64" ->
            RoastTarget("macosArm64", "MacosArm64", "Spectre.app/Contents/MacOS/spectre")
        "windows-x86_64" -> RoastTarget("windowsX64", "WindowsX64", "spectre.exe", "java.exe")
        else -> error("Unsupported Roast target: ${runtimeArchivePlatform()}")
    }

kotlin {
    // The CLI builds and tests on JDK 25 (the bundled runtime, and the one with the Leyden
    // AOT cache), but its bytecode targets 21: the CLI and its daemon run on JDK 21+, like
    // the published libraries and the injected agent-runtime.
    jvmToolchain(25)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        freeCompilerArgs.add("-Xjdk-release=21")
    }
    explicitApi()
}

tasks.withType<JavaCompile>().configureEach { options.release.set(21) }

dependencies {
    // App-session target/outcome/error types shared with the library surface (#682/#683).
    implementation(projects.core)
    implementation(projects.agent)
    implementation(projects.inputCoordinatorServer)
    implementation(projects.recording)
    runtimeOnly(projects.agentRuntime)
    runtimeOnly(projects.recordingLinux)
    runtimeOnly(projects.recordingMacos)
    runtimeOnly(projects.recordingWindows)
    implementation(libs.clikt)
    // Asks Windows whether an output stream is a console.
    implementation(libs.jna.platform)
    implementation(libs.kotlinx.serialization.cbor)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.mcp.kotlin.sdk.server)
    // Compose Hot Reload orchestration client (#211). Daemon/CLI/MCP only — never a dependency
    // of :core / :agent / :testing. Pin stays aligned with HotReloadVersions.PINNED.
    // `hot-reload-core` is required on the compile classpath for Task/Try/Either types exposed by
    // the orchestration public API (Kotlin does not re-export transitive compile deps).
    implementation(libs.compose.hotReload.orchestration)
    implementation(libs.compose.hotReload.core)
    implementation(libs.kotlinx.coroutines.core)

    detektPlugins(libs.compose.rules.detekt)

    testImplementation(libs.kotlin.testJunit5)
    testImplementation(libs.mcp.kotlin.sdk.client)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(projects.agentTestFixture)
    // Shared contract corpus, run on a real app session (#697).
    testImplementation(projects.testing)
}

val userGuideDir: Directory = rootProject.layout.projectDirectory.dir("docs/guide")

// Expand VERSION_NAME / project.version into the packaged classpath resource so MCP
// serverInfo.version (and any other CLI version surfaces) match the release metadata.
tasks.named<ProcessResources>("processResources") {
    val publishVersion = project.version.toString()
    inputs.property("spectre.version", publishVersion)
    filesMatching("spectre-build.properties") { expand(mapOf("version" to publishVersion)) }
    // `spectre guide` prints and searches the user guide from these copies (#561), so the
    // installed CLI always carries the guide for its own version. index.md is the site's
    // table of contents; `spectre guide` builds its own topic list.
    from(userGuideDir) {
        include("*.md")
        exclude("index.md")
        into("spectre-guide")
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // SpectreCliGuideTest lists docs/guide to check that every page is a bundled topic.
    inputs
        .dir(userGuideDir)
        .withPropertyName("userGuideDir")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty(
        "spectre.cli.testRuntimeClasspath",
        sourceSets.test.get().runtimeClasspath.asPath,
    )
    // Anti-stale guard for MCP serverInfo.version tests: must match build metadata, not a
    // hardcoded constant that only coincides with VERSION_NAME by accident.
    systemProperty("spectre.project.version", project.version.toString())
    providers.systemProperty("spectre.cli.distributionExecutable").orNull?.let { executable ->
        systemProperty("spectre.cli.distributionExecutable", executable)
    }
    // The built fixtures/accesskit executable for AppSessionContractCorpusTest.
    providers.systemProperty("spectre.accesskit.fixture").orNull?.let { fixture ->
        systemProperty("spectre.accesskit.fixture", fixture)
    }
    // Opt-in for AppWindowCaptureLiveTest, which needs a desktop that allows screen capture.
    providers.systemProperty("spectre.app.capture.live").orNull?.let { live ->
        systemProperty("spectre.app.capture.live", live)
    }
    // Same opt-in as :agent:test Windows attach UI e2e. Hosted windows-latest stays skip-safe;
    // Mattone / interactive desktops pass -Pspectre.agent.attachE2e.allowWindows=true for
    // DaemonFixtureIntegrationTest MCP/CLI fixture cells (#414).
    val allowWindowsAttachE2e =
        providers
            .gradleProperty("spectre.agent.attachE2e.allowWindows")
            .orElse(providers.systemProperty("dev.sebastiano.spectre.agent.attachE2e.allowWindows"))
            .orElse("")
    inputs.property("spectre.agent.attachE2e.allowWindows", allowWindowsAttachE2e)
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            val allowWin = allowWindowsAttachE2e.get().takeIf { it.isNotBlank() }
            if (allowWin != null) {
                listOf("-Ddev.sebastiano.spectre.agent.attachE2e.allowWindows=$allowWin")
            } else {
                emptyList()
            }
        }
    )
}
