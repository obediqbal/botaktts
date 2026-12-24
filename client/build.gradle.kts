import java.io.File
import java.nio.file.Files

plugins {
    application
}

val isDev: Provider<Boolean> =
    providers.gradleProperty("dev").map { it.equals("true", ignoreCase = true) }.orElse(false)

dependencies {
    implementation(project(":core"))

    // okhttp is transitive from :core at runtime but not on client's compile classpath.
    // Pin the same version as :core to avoid drift. Adds no new runtime artifact.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Provides Dispatchers.Main backed by the Swing event dispatch thread.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.7.3")
    implementation("com.formdev:flatlaf:3.6")

// https://mvnrepository.com/artifact/com.1stleg/jnativehook
    implementation("com.1stleg:jnativehook:2.1.0")
    implementation("net.java.dev.jna:jna:5.13.0")
    implementation("net.java.dev.jna:jna-platform:5.13.0")
    testImplementation(kotlin("test"))
    testImplementation("io.mockk:mockk:1.13.12")
}

// JVM flags that keep the memory footprint of this small, mostly idle app low: a single-threaded
// collector that hands unused heap back to the OS, a small initial heap (the default is 1/64 of
// the machine's RAM, most of which would fill with garbage before the first collection), and only
// the lightweight JIT compiler. The maximum heap is left at the JVM default so a very long
// message at a slow speaking rate, whose audio can reach tens of megabytes, still fits.
val appJvmArgs =
    listOf(
        "-XX:+UseSerialGC",
        "-Xms16m",
        "-XX:MinHeapFreeRatio=10",
        "-XX:MaxHeapFreeRatio=20",
        "-XX:TieredStopAtLevel=1",
        "-Xss512k",
    )

application {
    mainClass.set("dev.botak.client.MainKt")
    applicationDefaultJvmArgs = appJvmArgs + if (isDev.get()) listOf("-DisDev=true") else emptyList()
}

// Bundle the project version into a runtime resource read by VersionProvider (core).
val generateVersionProperties by tasks.registering {
    val outputDir = layout.buildDirectory.dir("generated/version")
    val versionValue = project.version.toString()
    inputs.property("version", versionValue)
    outputs.dir(outputDir)
    doLast {
        val dir = outputDir.get().asFile
        dir.mkdirs()
        File(dir, "version.properties").writeText("version=$versionValue\n")
    }
}

sourceSets.main {
    resources.srcDir(layout.buildDirectory.dir("generated/version"))
}

tasks.named("processResources") {
    dependsOn(generateVersionProperties)
}

tasks.test {
    useJUnitPlatform()
}
kotlin {
    jvmToolchain(17)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

tasks.register("printVersion") {
    doLast {
        println(project.version)
    }
}

// ---------------------------------------------------------------------------------------------
// Native distribution: a trimmed, compressed Java runtime (jlink) wrapped with a native launcher
// (jpackage) into a self-contained application folder that needs no installed Java.
// ---------------------------------------------------------------------------------------------

// The JDK modules the app needs. java.desktop covers Swing and Java Sound, jdk.crypto.ec the
// elliptic-curve TLS ciphers used by the HTTPS endpoints, jdk.httpserver the OBS subtitle page,
// and java.naming / java.xml are required by logback.
val runtimeModules =
    listOf(
        "java.base",
        "java.desktop",
        "java.logging",
        "java.naming",
        "java.xml",
        "jdk.crypto.ec",
        "jdk.httpserver",
    )

val packagingDir = layout.buildDirectory.dir("jpackage")
val runtimeImageDir = packagingDir.map { it.dir("runtime") }
val stagedLibsDir = packagingDir.map { it.dir("libs") }
val appImageDir = packagingDir.map { it.dir("app/BotakTTSClient") }
val distDir = layout.buildDirectory.dir("distributions")

// Clear the flag before Gradle can remove a stale app image, which happens before task actions.
val makeWindowsLauncherDeletable by tasks.registering {
    onlyIf { System.getProperty("os.name").startsWith("Windows") }
    doLast {
        val launcher = appImageDir.get().file("BotakTTSClient.exe").asFile
        if (launcher.isFile) {
            Files.setAttribute(launcher.toPath(), "dos:readonly", false)
        }
    }
}

tasks.named("clean") {
    dependsOn(makeWindowsLauncherDeletable)
}

// Home of the JDK 17 toolchain, whose jlink and jpackage tools build the distribution.
val jdkHome =
    javaToolchains
        .launcherFor { languageVersion.set(JavaLanguageVersion.of(17)) }
        .map { it.metadata.installationPath.asFile }

// Build the bundled Java runtime with only the modules above, zip-compressed and stripped of
// debug information, command-line tools (the app starts through its own launcher), headers and
// man pages.
val jlinkRuntime by tasks.registering {
    inputs.property("modules", runtimeModules)
    outputs.dir(runtimeImageDir)
    doLast {
        val output = runtimeImageDir.get().asFile
        // jlink refuses to write into an existing directory.
        delete(output)
        exec {
            commandLine(
                File(jdkHome.get(), "bin/jlink").absolutePath,
                "--add-modules",
                runtimeModules.joinToString(","),
                "--compress=2",
                "--strip-debug",
                "--strip-native-commands",
                "--no-header-files",
                "--no-man-pages",
                "--output",
                output.absolutePath,
            )
        }
    }
}

// Collect the application jar and its runtime dependencies into one folder for jpackage.
val stageLibs by tasks.registering(Sync::class) {
    from(tasks.jar)
    from(configurations.runtimeClasspath)
    into(stagedLibsDir)
}

// Create the self-contained application folder (launcher + jars + bundled runtime).
tasks.register("createDistributable") {
    dependsOn(jlinkRuntime, stageLibs, makeWindowsLauncherDeletable)
    val versionValue = project.version.toString()
    val mainJarName = tasks.jar.flatMap { it.archiveFileName }
    inputs.property("version", versionValue)
    inputs.property("jvmArgs", appJvmArgs)
    inputs.dir(stagedLibsDir)
    inputs.dir(runtimeImageDir)
    outputs.dir(appImageDir)
    doLast {
        val destination = appImageDir.get().asFile
        // jpackage refuses to overwrite an existing application folder.
        delete(destination)
        exec {
            commandLine(
                listOf(
                    File(jdkHome.get(), "bin/jpackage").absolutePath,
                    "--type",
                    "app-image",
                    "--name",
                    "BotakTTSClient",
                    "--app-version",
                    versionValue,
                    "--input",
                    stagedLibsDir.get().asFile.absolutePath,
                    "--main-jar",
                    mainJarName.get(),
                    "--main-class",
                    "dev.botak.client.MainKt",
                    "--runtime-image",
                    runtimeImageDir.get().asFile.absolutePath,
                    "--dest",
                    destination.parentFile.absolutePath,
                ) + appJvmArgs.flatMap { listOf("--java-options", it) },
            )
        }
    }
}

// Create distributions directory
tasks.register("prepareDistributions") {
    dependsOn("createDistributable")
    doLast {
        distDir.get().asFile.mkdirs()
    }
}

/**
 * Registers a task that compiles an NSIS script from `scripts/` against the application folder
 * and moves the resulting executable into the distributions folder.
 *
 * @param taskName Name of the task to register.
 * @param script File name of the NSIS script.
 * @param outputSuffix Suffix of the executable the script produces, after `BotakTTS-<version>-`.
 */
fun registerNsisTask(
    taskName: String,
    script: String,
    outputSuffix: String,
) = tasks.register(taskName) {
    dependsOn("prepareDistributions")
    doLast {
        exec {
            workingDir = file("${rootProject.projectDir}/scripts")
            commandLine(
                "makensis",
                "/DVERSION=${project.version}",
                "/DAPP_DIR=${appImageDir.get().asFile.absolutePath}",
                script,
            )
        }
        // Move the generated executable to the distributions folder
        val outputName = "BotakTTS-${project.version}-$outputSuffix.exe"
        val outputFile = file("${rootProject.projectDir}/scripts/$outputName")
        if (outputFile.exists()) {
            outputFile.copyTo(distDir.get().file(outputName).asFile, overwrite = true)
            outputFile.delete()
        }
    }
}

// Create installer executable task
registerNsisTask("createInstaller", "installer.nsi", "Setup")

// Create portable (self-extracting, no installation) executable task
registerNsisTask("createPortable", "portable.nsi", "Portable")

tasks.register("createEnigmaPortable") {
    group = "distribution"
    description = "Builds an experimental Windows x64 portable EXE with Enigma Virtual Box."
    dependsOn("createDistributable")

    val packerPath = providers.gradleProperty("enigmaConsole")
    val script = rootProject.layout.projectDirectory.file("scripts/create-enigma-portable.ps1")
    val output = distDir.map { it.file("BotakTTS-${project.version}-EnigmaPortable.exe") }
    doLast {
        check(System.getProperty("os.name").startsWith("Windows") && System.getProperty("os.arch") == "amd64") {
            "createEnigmaPortable requires a Windows x64 JDK."
        }
        val args =
            listOf(
                "powershell.exe",
                "-NoProfile",
                "-NonInteractive",
                "-ExecutionPolicy",
                "Bypass",
                "-File",
                script.asFile.absolutePath,
                "-AppImage",
                appImageDir.get().asFile.absolutePath,
                "-OutputFile",
                output.get().asFile.absolutePath,
            )
        exec {
            commandLine(args + packerPath.orNull?.let { listOf("-EnigmaConsole", it) }.orEmpty())
        }
    }
}
