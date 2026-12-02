import java.net.Socket
import java.util.Properties
import java.util.concurrent.TimeUnit

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.multiplatform)
    // KSP before Kotest: Kotest's plugin generates the test entry points for wasm through it.
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotest)
}

// API URL and Google client id compiled into the app: environment variables win over this machine's
// local.properties (e.g. the local server for the IDE's Run and Debug, LOCAL_DEVELOPMENT.md), which wins over
// gradle.properties. A blank variable counts as missing: CI sets an empty one for an unset repository variable.
val localProperties = providers.fileContents(rootProject.layout.projectDirectory.file("local.properties")).asText
    .map { text -> Properties().apply { load(text.reader()) } }

fun setting(env: String, property: String) = providers.environmentVariable(env).filter { it.isNotBlank() }
    .orElse(localProperties.map { it.getProperty(property).orEmpty() }.filter { it.isNotBlank() })
    .orElse(providers.gradleProperty(property))

/** A Chrome or Chromium for the wasm browser tests, or null if this machine has none. */
fun headlessChrome(): String? {
    providers.environmentVariable("CHROME_BIN").orNull?.takeIf { it.isNotBlank() }?.let { return it }
    val onPath = providers.environmentVariable("PATH").orNull.orEmpty().split(File.pathSeparator)
        .flatMap { dir -> listOf("google-chrome", "google-chrome-stable", "chromium", "chromium-browser").map { File(dir, it) } }
    val playwright = File(System.getProperty("user.home"), ".cache/ms-playwright").listFiles().orEmpty()
        .filter { it.name.startsWith("chromium-") }.sortedDescending().map { File(it, "chrome-linux64/chrome") }
    return (onPath + playwright).firstOrNull { it.canExecute() }?.path
}

// End-to-end tests (-Pe2e, see LOCAL_DEVELOPMENT.md). The browser tests then run against a local server.
// The server starts with this build. The whole build is compiled for that server, with development sign-in.
// That is the same build as scripts/local-dev.sh makes.
// The IDE's gutter icon runs a spec with `--tests <class>`. It cannot add -Pe2e. So an end-to-end spec named on the
// command line turns the flag on.
val e2eSpecNamed = gradle.startParameter.taskRequests.any { request -> request.args.any { "kapelusz.app.e2e." in it } }
val e2e = providers.gradleProperty("e2e").isPresent || e2eSpecNamed
val e2ePort = 8787
val e2eApiUrl = "http://localhost:$e2ePort"

val generateAppConfig = tasks.register("generateAppConfig") {
    val apiUrl = if (e2e) provider { e2eApiUrl } else setting("KAPELUSZ_API_URL", "kapelusz.apiUrl")
    val webClientId = setting("KAPELUSZ_GOOGLE_WEB_CLIENT_ID", "kapelusz.googleWebClientId")
    val webUrl = setting("KAPELUSZ_WEB_URL", "kapelusz.webUrl")
    // Sign-in as a made-up user, for the local server (LOCAL_DEVELOPMENT.md); never set for a release.
    val devSignIn = if (e2e) provider { true } else setting("KAPELUSZ_DEV_SIGN_IN", "kapelusz.devSignIn").orElse("false").map { it.toBoolean() }
    // Without a key (local builds, unless set) there is no map to pick a place on.
    val mapsKey = setting("KAPELUSZ_GOOGLE_MAPS_ANDROID_KEY", "kapelusz.googleMapsAndroidKey").orElse("")
    val versionName = providers.gradleProperty("kapelusz.versionName")
    // CI passes an increasing number (its run number + 10); local builds are "dev".
    val versionCode = providers.environmentVariable("KAPELUSZ_VERSION_CODE").orElse("0")
    inputs.property("versionName", versionName)
    inputs.property("versionCode", versionCode)
    inputs.property("apiUrl", apiUrl)
    inputs.property("webUrl", webUrl)
    inputs.property("webClientId", webClientId)
    inputs.property("devSignIn", devSignIn)
    // What scripts/deploy.sh builds (and any other release): asked for by name, so known before the build runs.
    val release = gradle.startParameter.taskNames.any { it.contains("Release") || it.endsWith("wasmJsBrowserDistribution") }
    inputs.property("release", release)
    inputs.property("hasMapsKey", mapsKey.map { it.isNotBlank() })
    val output = layout.buildDirectory.dir("generated/appConfig/kotlin")
    outputs.dir(output)
    doLast {
        // A release (Google Play, the website) never signs in without Google, and dev sign-in only goes with a local server.
        check(!devSignIn.get() || !release) { "kapelusz.devSignIn is set (local.properties or KAPELUSZ_DEV_SIGN_IN): no release with it" }
        check(!devSignIn.get() || Regex("http://(10\\.0\\.2\\.2|localhost|127\\.0\\.0\\.1)(:\\d+)?/?").matches(apiUrl.get())) {
            "kapelusz.devSignIn is only for a local API (LOCAL_DEVELOPMENT.md), not ${apiUrl.get()}"
        }
        val file = output.get().file("com/jacekgajek/kapelusz/app/AppConfig.kt").asFile
        file.parentFile.mkdirs()
        file.writeText(
            """
            |package com.jacekgajek.kapelusz.app
            |
            |/** Generated by the generateAppConfig Gradle task. */
            |object AppConfig {
            |    const val API_URL = "${apiUrl.get().trimEnd('/')}"
            |    const val GOOGLE_WEB_CLIENT_ID = "${webClientId.get()}"
            |    const val WEB_URL = "${webUrl.get().trimEnd('/')}"
            |    const val VERSION_NAME = "${versionName.get()}"
            |    const val VERSION_CODE = ${versionCode.get().toInt()}
            |
            |    /** Whether the Android app has a Google Maps key, so a place can be picked on a map. */
            |    const val HAS_MAPS_KEY = ${mapsKey.get().isNotBlank()}
            |
            |    /** Sign-in as a made-up user instead of Google's, for the local server (LOCAL_DEVELOPMENT.md). */
            |    const val DEV_SIGN_IN = ${devSignIn.get()}
            |
            |    /** Shown in a corner of the app, e.g. "0.5.0 (7)"; local builds say "dev". */
            |    val VERSION_LABEL: String get() = if (VERSION_CODE > 0) "${'$'}VERSION_NAME (${'$'}VERSION_CODE)" else "${'$'}VERSION_NAME (dev)"
            |}
            |
            """.trimMargin(),
        )
    }
}

/**
 * The local server (localServer/) for the end-to-end tests. One process per build. It keeps its data in memory.
 * The first test task that needs it starts it. It stops when the build ends. Its output goes to [Params.log].
 */
abstract class LocalServerService :
    BuildService<LocalServerService.Params>,
    AutoCloseable {
    interface Params : BuildServiceParameters {
        val java: RegularFileProperty
        val classpath: ConfigurableFileCollection
        val port: Property<Int>
        val log: RegularFileProperty
    }

    private var process: Process? = null

    @Synchronized
    fun start() {
        if (process != null) return
        val log = parameters.log.get().asFile.apply { parentFile.mkdirs() }
        val port = parameters.port.get()
        // Another server may already use this port, for example scripts/local-dev.sh. The tests would write into it.
        check(!listening(port)) { "Something already listens on localhost:$port; the end-to-end tests need the port for their own server" }
        val started = ProcessBuilder(
            parameters.java.get().asFile.path,
            "-cp",
            parameters.classpath.asPath,
            "com.jacekgajek.kapelusz.local.LocalServerKt",
            "--memory",
        ).redirectErrorStream(true).redirectOutput(log).apply {
            environment()["KAPELUSZ_LOCAL_PORT"] = port.toString()
            environment()["WEB_URL"] = "http://localhost:$port"
        }.start()
        process = started
        val deadline = System.currentTimeMillis() + 60_000
        while (!listening(port)) {
            check(started.isAlive) { "The local server stopped: ${log.readText().takeLast(2000)}" }
            check(System.currentTimeMillis() < deadline) { "The local server did not listen on $port within a minute: ${log.readText().takeLast(2000)}" }
            Thread.sleep(200)
        }
    }

    private fun listening(port: Int) = runCatching { Socket("localhost", port).close() }.isSuccess

    override fun close() {
        process?.let {
            it.destroy()
            if (!it.waitFor(10, TimeUnit.SECONDS)) it.destroyForcibly()
        }
        process = null
    }
}

/** Starts the local server before a task runs. A class, not a lambda: the configuration cache cannot store a lambda from the build script. */
class StartLocalServer(private val service: Provider<LocalServerService>) : Action<Task> {
    override fun execute(task: Task) = service.get().start()
}

val localServerClasspath = configurations.create("localServerClasspath") {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    localServerClasspath(project(":localServer"))
}

val localServer = gradle.sharedServices.registerIfAbsent("kapeluszLocalServer", LocalServerService::class) {
    // Store the path, not the provider. The configuration cache cannot store the toolchain provider.
    parameters.java.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(libs.versions.jvm.target.get())) }.get().executablePath)
    parameters.classpath.from(localServerClasspath)
    parameters.port.set(e2ePort)
    parameters.log.set(layout.buildDirectory.file("e2e/local-server.log"))
}

kotlin {
    jvmToolchain(libs.versions.jvm.target.get().toInt())

    android {
        namespace = "com.jacekgajek.kapelusz.app"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()
        androidResources.enable = true
        // Runs commonTest on the JVM; UI-free client logic is tested there.
        withHostTest {}
    }

    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
    wasmJs {
        outputModuleName.set("composeApp")
        browser {
            commonWebpackConfig {
                outputFileName = "composeApp.js"
            }
            // In headless Chrome, e.g. for the IndexedDB storage: CHROME_BIN, else a Chrome on the PATH
            // (CI) or one installed by Playwright. Skipped where there is none; commonTest also runs as Android host tests.
            testTask {
                val chrome = headlessChrome()
                enabled = chrome != null
                // Without Chrome this task is normally skipped. An end-to-end run without Chrome would be green with no tests. Fail instead.
                check(!e2e || chrome != null) { "No Chrome for the end-to-end tests: install one or set CHROME_BIN" }
                useKarma { useChromeHeadlessNoSandbox() }
                if (chrome != null) environment("CHROME_BIN", chrome)
                // The resources the screens under test read; served by karma.config.d/ui-tests.js.
                dependsOn("wasmJsProcessResources")
                environment("COMPOSE_TEST_RESOURCES", layout.buildDirectory.dir("processedResources/wasmJs/main").get().asFile.absolutePath)
                // The end-to-end specs need the local server. karma.config.d/ui-tests.js tells the page that it is there.
                if (e2e) {
                    environment("KAPELUSZ_E2E_API", e2eApiUrl)
                    // Run one spec only. Give part of its class name, e.g. -Pe2e.spec=FirstEvent. All other specs are skipped,
                    // the ordinary browser tests too.
                    val spec = providers.gradleProperty("e2e.spec")
                    spec.orNull?.let { environment("KAPELUSZ_E2E_SPEC", it) }
                    // Gradle does not see the environment as an input. Declare the spec, so another spec is a new run.
                    inputs.property("e2eSpec", spec.orElse(""))
                    dependsOn(localServerClasspath)
                    usesService(localServer)
                    doFirst(StartLocalServer(localServer))
                }
            }
        }
        binaries.executable()
    }

    sourceSets {
        commonMain {
            kotlin.srcDir(generateAppConfig)
        }
        commonMain.dependencies {
            api(project(":shared"))
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(libs.compose.ui.backhandler)
            implementation(libs.compose.material3)
            implementation(libs.compose.components.resources)
            implementation(libs.compose.material.icons.extended)
            implementation(libs.navigation.compose)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.ktor.client.core)
            // Google photos of members.
            implementation(libs.coil.compose)
            implementation(libs.coil.network.ktor3)
            // The invite's QR code: only the encoder; it's drawn in Compose.
            implementation(libs.qrcode.kotlin)
            implementation(libs.pdfkmp)
        }
        androidMain.dependencies {
            // Scanning an invite's QR code in Join band: Play services' own scanner, no camera permission.
            implementation(libs.play.services.code.scanner)
            implementation(libs.ktor.client.android)
            implementation(libs.androidx.activity.compose)
            implementation(libs.androidx.exifinterface)
            implementation(libs.androidx.work.runtime)
            implementation(libs.androidx.credentials)
            implementation(libs.androidx.credentials.play.services)
            implementation(libs.googleid)
            // Picking a place on a map for Location.
            implementation(libs.maps.compose)
            // Sync messages, not notifications: messaging only, no Analytics.
            implementation(libs.firebase.messaging)
            // Updates from Google Play offered in the app.
            implementation(libs.play.app.update)
        }
        wasmJsMain.dependencies {
            implementation(libs.ktor.client.js)
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
            implementation(libs.kotest.framework.engine)
            implementation(libs.kotest.assertions.core)
        }
        getByName("androidHostTest").dependencies {
            implementation(libs.kotest.runner.junit5)
        }
        // Compose UI smoke tests run in the browser (REFACTORING.md 4.6): the app has no JVM target, and the Android
        // host tests have no Activity to put a composition in.
        wasmJsTest.dependencies {
            @OptIn(org.jetbrains.compose.ExperimentalComposeLibrary::class)
            implementation(compose.uiTest)
        }
    }
}

// Kotest runs on the JVM through the JUnit Platform.
tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}

/**
 * Every string key is used, and the Polish file has exactly the English keys (REFACTORING.md 6.2): a key nobody reads
 * is noise, and a missing translation shows English to a Polish user without anyone noticing.
 */
val checkStringKeys = tasks.register("checkStringKeys") {
    val resources = layout.projectDirectory.dir("src/commonMain/composeResources")
    val sources = listOf(layout.projectDirectory.dir("src"), rootProject.layout.projectDirectory.dir("androidApp/src"))
    val stamp = layout.buildDirectory.file("stringKeys/checked")
    sources.forEach { inputs.dir(it) }
    outputs.file(stamp)
    doLast {
        val declared = Regex("<(?:string|plurals) name=\"(\\w+)\"")
        fun keys(dir: String) = resources.dir(dir).asFile.listFiles { f -> f.extension == "xml" }.orEmpty()
            .flatMap { file -> declared.findAll(file.readText()).map { it.groupValues[1] } }.toSet()
        val english = keys("values")
        val polish = keys("values-pl")
        val used = Regex("Res\\.(?:string|plurals)\\.(\\w+)")
        val referenced = sources.flatMap { dir -> dir.asFile.walk().filter { it.extension == "kt" }.toList() }
            .flatMap { file -> used.findAll(file.readText()).map { it.groupValues[1] } }.toSet()
        val unused = english - referenced
        val untranslated = english - polish
        val stray = polish - english
        check(unused.isEmpty() && untranslated.isEmpty() && stray.isEmpty()) {
            "String keys: unused $unused; missing in values-pl $untranslated; only in values-pl $stray"
        }
        stamp.get().asFile.apply { parentFile.mkdirs() }.writeText("${english.size} keys\n")
    }
}
tasks.named("check") { dependsOn(checkStringKeys) }

compose.resources {
    publicResClass = false
    packageOfResClass = "com.jacekgajek.kapelusz.app.generated"
    generateResClass = always
}

// Kotlin's default wasm-opt pipeline runs -O3 five times plus --gufa and -Oz: ~4x slower than a single -O2 pass for
// ~15% smaller compressed output. The feature flags are required; everything after them is a speed/size trade-off.
tasks.withType<org.jetbrains.kotlin.gradle.targets.wasm.binaryen.BinaryenExec>().configureEach {
    binaryenArguments.set(
        listOf(
            "--enable-gc", "--enable-reference-types", "--enable-exception-handling", "--enable-bulk-memory",
            "--enable-stack-switching", "--enable-multivalue", "--enable-nontrapping-float-to-int",
            "--no-inline=kotlin.wasm.internal.throwValue", "--no-inline=kotlin.wasm.internal.getKotlinException",
            "--no-inline=kotlin.wasm.internal.jsToKotlinStringAdapter",
            "--inline-functions-with-loops", "--traps-never-happen", "--fast-math", "--closed-world", "-O2",
        ),
    )
}
