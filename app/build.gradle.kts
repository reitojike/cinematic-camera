import java.security.MessageDigest
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("io.github.takahirom.roborazzi")
}

// Host-only shader regression tests. Nothing is added to an APK or a normal test run.
val gpuMesa = providers.gradleProperty("cinematicGpuMesa").orNull == "true"

// Draft opt-in: default debug builds require no signing inputs and remain unchanged.
val cinematicSigningMode = providers.environmentVariable("CINEMATIC_SIGNING_MODE").orElse("ephemeral_debug").get()
require(cinematicSigningMode in setOf("ephemeral_debug", "stable_internal")) {
    "CINEMATIC_SIGNING_MODE must be ephemeral_debug or stable_internal"
}
val stableInternalSigning = cinematicSigningMode == "stable_internal"
fun requiredSigningInput(name: String): String = providers.environmentVariable(name).orNull
    ?.takeIf { it.isNotBlank() } ?: throw GradleException("Stable internal signing requires environment input: $name")
if (stableInternalSigning) {
    require(!gradle.startParameter.isConfigurationCacheRequested) { "Stable signing requires --no-configuration-cache" }
}
val cameraX = "1.7.0"

android {
    namespace = "dev.cinematic.p0"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    ndkVersion = "29.0.14206865"
    externalNativeBuild {
        cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" }
    }
    defaultConfig {
        buildConfigField("String", "CAMERAX_VERSION", "\"$cameraX\"")
        applicationId = "dev.cinematic.p0"
        manifestPlaceholders["cinematicAppLabel"] = "Cinematic Camera Probe"
        manifestPlaceholders["cinematicTestTarget"] = "dev.cinematic.p0"
        minSdk = 33
        targetSdk = 37
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = providers.environmentVariable("CINEMATIC_VERSION_CODE").orNull?.toInt() ?: 10
        versionName = providers.environmentVariable("CINEMATIC_VERSION_NAME").orNull ?: "0.0.10-p05"
    }
    buildFeatures { compose = true; buildConfig = true }
    // Shared test fixtures and GPU diagnostics are only compiled for tests.
    sourceSets.getByName("test").kotlin.srcDir("src/testSupport/java")
    sourceSets.getByName("androidTest").kotlin.srcDir("src/testSupport/java")
    signingConfigs {
        if (stableInternalSigning) {
            create("cinematicInternal") {
                storeFile = file(requiredSigningInput("CINEMATIC_INTERNAL_KEYSTORE_FILE")).also {
                    require(it.isFile) { "Stable internal signing keystore is missing" }
                }
                storeType = "PKCS12"
                storePassword = requiredSigningInput("CINEMATIC_INTERNAL_STORE_PASSWORD")
                keyAlias = requiredSigningInput("CINEMATIC_INTERNAL_KEY_ALIAS")
                keyPassword = requiredSigningInput("CINEMATIC_INTERNAL_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        getByName("release") {
            isDebuggable = false
            if (stableInternalSigning) signingConfig = signingConfigs.getByName("cinematicInternal")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        val roborazziRecordRequested = providers.gradleProperty("roborazzi.test.record").orNull == "true" ||
            gradle.startParameter.taskNames.any { it.contains("recordRoborazzi", ignoreCase = true) }
        unitTests.all {
            it.inputs.file(layout.projectDirectory.file("build.gradle.kts"))
            it.systemProperties["robolectric.pixelCopyRenderMode"] = "hardware"
            if (it.name == "testDebugUnitTest" && !roborazziRecordRequested) {
                it.systemProperty("roborazzi.test.verify", "true")
                it.systemProperty("roborazzi.output.dir", file("src/test/snapshots/debug").absolutePath)
                it.inputs.dir("src/test/snapshots/debug")
            }
        }
        if (gpuMesa) {
            unitTests.all {
                if (it.name != "testDebugUnitTest") return@all
                it.systemProperty("gpu.mesa.assetRoot", file("src/main/assets/gpu").absolutePath)
                it.systemProperty("gpu.mesa.testAssetRoot", file("src/androidTest/assets/gpu").absolutePath)
                it.systemProperty(
                    "gpu.mesa.goldenBaseline",
                    rootProject.file("docs/gpu-golden-baselines/golden-20261112-131916-51b691ad/capture.json").absolutePath,
                )
                it.systemProperty(
                    "gpu.mesa.debManifest",
                    rootProject.file("tools/gpu-mesa/mesa-debs-manifest.txt").absolutePath,
                )
                it.systemProperty(
                    "gpu.mesa.installRecord",
                    rootProject.file("mesa-install-record/dpkg-after.txt").absolutePath,
                )
                val test = it
                listOf("Golden", "GoldenCases", "GoldenRunId", "GoldenDir", "GoldenBaseCommit", "GoldenBaseTree",
                    "MeasureFenceAwait", "LargeExport")
                    .forEach { suffix ->
                        providers.gradleProperty("cinematicGpuMesa$suffix").orNull?.let { value ->
                            test.systemProperty("gpu.mesa.${suffix.replaceFirstChar { it.lowercaseChar() }}", value)
                        }
                    }
                it.maxHeapSize = "3g"
                it.maxParallelForks = 1
                it.testLogging { events("passed", "failed", "skipped"); showStandardStreams = true }
                it.reports.junitXml.outputLocation.set(layout.buildDirectory.dir("test-results/gpuMesa/${it.name}"))
                it.reports.html.outputLocation.set(layout.buildDirectory.dir("reports/tests/gpuMesa/${it.name}"))
                // Assets live outside the normal JVM test inputs: shader-only edits must rerun the test.
                it.inputs.dir("src/main/assets/gpu")
                it.inputs.dir("src/androidTest/assets/gpu")
                // A different Mesa/driver must execute, never reuse a cached success.
                it.outputs.upToDateWhen { false }
                it.outputs.cacheIf { false }
            }
        }
        managedDevices {
            localDevices {
                create("pixel9aapi37") {
                    device = "Pixel 9a"
                    sdkVersion = 37
                    systemImageSource = "google"
                }
                // Automated Test Device: no SystemUI/IME/most Google apps, hardware rendering disabled.
                create("pixel9aapi37atd") {
                    device = "Pixel 9a"
                    sdkVersion = 37
                    systemImageSource = "google-atd"
                }
            }
        }
    }
    lint {
        abortOnError = true
    }
    if (gpuMesa) {
        sourceSets.getByName("testDebug").kotlin.srcDir("src/testGpuMesa/java")
    }
}
if (gpuMesa) {
    // AGP's AndroidSourceDirectorySet has no include/exclude API. Add only the
    // three shared helpers to Kotlin's source inputs, in place and without copies.
    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
        if (name == "compileDebugUnitTestKotlin") {
            source(fileTree("src/androidTest/java/dev/cinematic/p0/gpu/reference") {
                include("GpuReferenceImages.kt", "GpuTolerances.kt", "ImageDiff.kt")
            })
        }
    }
}
roborazzi {
    outputDir.set(file("src/test/snapshots"))
    @OptIn(com.github.takahirom.roborazzi.ExperimentalRoborazziApi::class)
    separateOutputDirs.set(true)
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.camera:camera-core:$cameraX")
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-view:$cameraX")
    implementation("androidx.camera:camera-video:$cameraX")
    testImplementation(composeBom)
    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.82.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.82.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-junit-rule:1.82.0")
    if (gpuMesa) {
        val lwjgl = "3.4.3"
        add("testDebugImplementation", "org.lwjgl:lwjgl:$lwjgl")
        add("testDebugImplementation", "org.lwjgl:lwjgl-egl:$lwjgl")
        add("testDebugImplementation", "org.lwjgl:lwjgl-opengles:$lwjgl")
        add("testDebugRuntimeOnly", "org.lwjgl:lwjgl:$lwjgl:natives-linux")
        add("testDebugRuntimeOnly", "org.lwjgl:lwjgl-opengles:$lwjgl:natives-linux")
    }
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    implementation("com.google.android.gms:play-services-mlkit-face-detection:17.1.0")
    implementation("com.google.android.gms:play-services-base:18.11.1")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.4.1")
}

// Preserve license/notice files at AAR/JAR roots: Android packaging does not copy these into assets itself.
for (buildTypeName in listOf("debug", "release")) {
    val cap = buildTypeName.replaceFirstChar { it.uppercaseChar() }
    val noticesDir = layout.buildDirectory.dir("notices/$buildTypeName").get().asFile
    android.sourceSets.getByName(buildTypeName).assets.srcDir(noticesDir)
    val notices = tasks.register("stage${cap}Notices") {
        outputs.upToDateWhen { false }
        doLast {
            require(noticesDir.canonicalFile.toPath().startsWith(layout.buildDirectory.get().asFile.canonicalFile.toPath()))
            noticesDir.deleteRecursively()
            val inventory = mutableListOf("coordinate\tsha256\tnotice_entries")
            configurations.getByName("${buildTypeName}RuntimeClasspath").resolvedConfiguration.resolvedArtifacts
                .sortedBy { it.moduleVersion.id.toString() }.forEach { artifact ->
                    val coordinate = artifact.moduleVersion.id.toString()
                    val hash = MessageDigest.getInstance("SHA-256").digest(artifact.file.readBytes())
                        .joinToString("") { "%02x".format(it) }
                    var count = 0
                    if (artifact.file.isFile && (artifact.file.name.endsWith(".aar") ||
                            artifact.file.name.endsWith(".jar") || artifact.file.name.endsWith(".zip"))) {
                        ZipFile(artifact.file).use { archive ->
                            archive.entries().asSequence().filter { !it.isDirectory }.forEach { entry ->
                                val leaf = entry.name.substringAfterLast('/').lowercase()
                                if (leaf.startsWith("license") || leaf.startsWith("notice") || leaf.startsWith("third_party_licenses")) {
                                    val target = noticesDir.resolve("licenses/${coordinate.replace(':', '_')}/$count-${entry.name.substringAfterLast('/')}")
                                    target.parentFile.mkdirs()
                                    archive.getInputStream(entry).use { input -> target.outputStream().use { input.copyTo(it) } }
                                    count++
                                }
                            }
                        }
                    }
                    inventory += "$coordinate\t$hash\t$count"
                }
            noticesDir.mkdirs()
            noticesDir.resolve("dependency-inventory.tsv").writeText(inventory.joinToString("\n") + "\n")
        }
    }
    tasks.configureEach {
        if (name == "merge${cap}Assets") dependsOn(notices)
    }
}
