import java.io.File
import java.util.Properties
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.testing.Test

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

fun envValue(name: String): String? =
    providers.environmentVariable(name).orNull?.takeIf { it.isNotBlank() }

val fdroidBuild = providers.gradleProperty("karchiver.fdroid")
    .map { it.toBooleanStrict() }.orElse(false).get()
// CI may stage explicitly built ABI libraries, but must not skip a task
// whose mapped generated-source provider is still registered with AGP.
val prebuiltNative = providers.gradleProperty("karchiver.prebuiltNative")
    .map { it.toBooleanStrict() }.orElse(false).get()
require(!fdroidBuild || !prebuiltNative) { "F-Droid requires a native source build" }
// KArchiver links the zesven Rust rlib into its own JNI cdylib. Cargo-ndk may
// also copy zesven's standalone cdylib, but it is not needed by the app.
val prebuiltAbis = listOf("arm64-v8a", "x86_64").filter { abi ->
    file("src/main/jniLibs/$abi/libkarchiver_rs.so").let { it.isFile && it.length() > 0 }
}
require(!prebuiltNative || prebuiltAbis.isNotEmpty()) { "No complete prebuilt Android ABI is available" }
val releaseKeystore = if (fdroidBuild) null else envValue("KARCHIVER_KEYSTORE")
val ephemeralDebugKeystore = if (fdroidBuild) null else envValue("KARCHIVER_DEBUG_KEYSTORE")
// This flag controls a read-only estimate, not extraction or beta mode.
val bridgeSpaceCheck = providers.gradleProperty("karchiver.bridgeSpaceCheck")
    .map { it.toBooleanStrict() }.orElse(true)
// Coverage instruments host unit-test code only; normal APK builds are unchanged.
val unitCoverage = providers.gradleProperty("karchiver.unitCoverage")
    .map { it.toBooleanStrict() }.orElse(false).get()
val testMode = providers.gradleProperty("karchiver.testMode")
    .map { it.toBooleanStrict() }.orElse(false).get()
// Isolated, live-code device testing must never replace the installed production app.
val releaseGate = providers.gradleProperty("karchiver.releaseGate")
    .map { it.toBooleanStrict() }.orElse(false).get()
require(!(testMode && releaseGate)) { "releaseGate requires live code; testMode is synthetic" }
// Live builds isolate archive operations by default. Retain the legacy
// flag for diagnostic debug builds and reject contradictory values.
val isolatedArchiveProperty = providers.gradleProperty("karchiver.isolatedArchiveInspection")
    .map { it.toBooleanStrict() }.orNull
val legacyIsolationProperty = providers.gradleProperty("karchiver.isolatedZipInspection")
    .map { it.toBooleanStrict() }.orNull
require(isolatedArchiveProperty == null || legacyIsolationProperty == null ||
    isolatedArchiveProperty == legacyIsolationProperty) { "Conflicting archive isolation options" }
val isolatedZipInspection = isolatedArchiveProperty ?: legacyIsolationProperty ?: !testMode
require(!isolatedZipInspection || !testMode) { "Synthetic tasks cannot exercise archive isolation" }
require(!fdroidBuild || (isolatedZipInspection && !testMode && !releaseGate && bridgeSpaceCheck.get())) {
    "F-Droid requires the normal production feature set"
}
val generatedJniLibsDir = layout.buildDirectory.dir("generated/jniLibs")

abstract class IsolatedTestFixtures : DefaultTask() {
    @get:InputFiles abstract val volumes: ConfigurableFileCollection
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction fun copyVolumes() {
        outputDir.get().asFile.deleteRecursively()
        volumes.forEach { source ->
            source.copyTo(outputDir.file(source.name).get().asFile, overwrite = true)
        }
    }
}

val isolatedTestFixtures = tasks.register<IsolatedTestFixtures>("isolatedTestFixtures") {
    volumes.from(fileTree("src/test/resources/molt") {
        include("native-rar5-store-volumes.bin", "classic-spanned-*-fixture.zip",
            "classic-split-infozip-fixture.zip", "classic-split-zip64-fixture.zip")
    })
}

android {
    namespace = "com.kerneldroid.karchiver"
    // F-Droid rejects the optional Google Play dependency-info signing
    // block. Keep GitHub and F-Droid release inputs equivalent.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    buildToolsVersion = "37.0.0"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    signingConfigs {
        if (releaseKeystore != null) {
            val storePass = envValue("KARCHIVER_STORE_PASSWORD")
            val keyAliasVal = envValue("KARCHIVER_KEY_ALIAS")
            val keyPass = envValue("KARCHIVER_KEY_PASSWORD")
            require(!storePass.isNullOrBlank() && !keyAliasVal.isNullOrBlank() && !keyPass.isNullOrBlank()) {
                "KARCHIVER_KEYSTORE is set, but KARCHIVER_STORE_PASSWORD, KARCHIVER_KEY_ALIAS, and KARCHIVER_KEY_PASSWORD must all be non-blank."
            }
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = storePass
                keyAlias = keyAliasVal
                keyPassword = keyPass
            }
        }
        if (ephemeralDebugKeystore != null) {
            create("debugEphemeral") {
                storeFile = file(ephemeralDebugKeystore)
                storePassword = envValue("KARCHIVER_DEBUG_STORE_PASSWORD")
                keyAlias = envValue("KARCHIVER_DEBUG_KEY_ALIAS")
                keyPassword = envValue("KARCHIVER_DEBUG_KEY_PASSWORD")
            }
        }
    }

    defaultConfig {
        applicationId = "com.kerneldroid.karchiver"
        minSdk = 26
        targetSdk = 37
        versionCode = 20261205
        versionName = "2026.12.5-beta"
        buildConfigField("boolean", "BRIDGE_SPACE_CHECK", bridgeSpaceCheck.get().toString())
        buildConfigField("boolean", "ISOLATED_ZIP_INSPECTION", isolatedZipInspection.toString())
        manifestPlaceholders["isolatedZipInspectionEnabled"] = isolatedZipInspection.toString()

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            // A one-ABI debug build must not advertise an ABI containing only
            // dependency-contributed libraries but no KArchiver engine.
            abiFilters += if (prebuiltNative) prebuiltAbis else listOf("arm64-v8a", "x86_64")
        }
    }

    // Only the selected entry point is compiled. Release always uses live tasks.
    // All supported languages must remain available when the user switches offline.
    bundle { language { enableSplit = false } }
    sourceSets {
        if (!prebuiltNative) {
            // Source-build mode never packages stale developer-staged native
            // libraries. Only Cargo's generated source directory is admitted.
            getByName("main").jniLibs.directories.clear()
        }
        if (testMode) {
            getByName("release").kotlin.directories.add("src/live/kotlin")
            getByName("debug").apply {
                kotlin.directories.add("src/testMode/kotlin")
                res.directories.add("src/testMode/res")
            }
            maybeCreate("testDebug").kotlin.directories.add("src/testModeUnit/kotlin")
        } else {
            getByName("main").kotlin.directories.add("src/live/kotlin")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
        debug {
            if (testMode) {
                applicationIdSuffix = ".testmode"
                versionNameSuffix = "-test"
            }
            if (releaseGate) {
                applicationIdSuffix = ".releasegate"
                versionNameSuffix = "-releasegate"
            }
            isMinifyEnabled = false
            isShrinkResources = false
            enableUnitTestCoverage = unitCoverage
            (signingConfigs.findByName("debugEphemeral") ?: signingConfigs.getByName("debug"))
                .let { signingConfig = it }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }
    buildFeatures {
        compose = true
        aidl = true
        buildConfig = true
    }
    packaging {
        jniLibs {
            useLegacyPackaging = false
            // Apply to both Cargo-generated and staged prebuilt inputs.
            // Other libraries contributed by Android dependencies are unaffected.
            excludes += "**/libzesven.so"
        }
    }
    ndkVersion = "28.2.13676358"
    lint {
        abortOnError = true
        checkReleaseBuilds = true
        error += "NotificationPermission"
    }
}

// JVM tests exercise the JNI bridge, including the missing-library path.
tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

// A Linux host .so is not an Android ABI library. CI supplies its own
// explicitly built host library so native-dependent JVM tests cannot
// silently skip simply because the APK contains only Android binaries.
providers.gradleProperty("karchiver.hostNativeDir").orNull?.let { path ->
    val hostDirectory = file(path)
    val hostLibrary = File(hostDirectory, "libkarchiver_rs.so")
    require(hostLibrary.isFile) { "Requested Linux host JNI library is missing" }
    tasks.withType<Test>().configureEach {
        inputs.file(hostLibrary).withPathSensitivity(PathSensitivity.NONE)
        systemProperty("java.library.path", hostDirectory.absolutePath)
        systemProperty("karchiver.requireHostNative", "true")
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(project(":karchiver-text"))
    coreLibraryDesugaring(libs.desugar.jdk.libs)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.material)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.adaptive)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.material.kolor)
    implementation(libs.coil.compose)
    implementation(libs.coil.svg)
    implementation(libs.coil.video)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.nightzuku.api)
    implementation(libs.nightzuku.provider)

    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:${libs.versions.coroutines.get()}")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

abstract class CargoBuildTask : Exec() {
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty
}

val cargoBuildTask = tasks.register<CargoBuildTask>("cargoBuild") {
    val rustDir = layout.projectDirectory.dir("../rust")
    val abiFiltersList = listOf("arm64-v8a", "x86_64")
    val localPropsText: String? = providers
        .fileContents(rootProject.layout.projectDirectory.file("local.properties"))
        .asText
        .orNull
    val localPropsSdkDir: String? = localPropsText
        ?.let { text -> Properties().apply { load(text.reader()) }.getProperty("sdk.dir") }
        ?.takeIf { it.isNotBlank() }
    val sdkDir: String? = envValue("ANDROID_SDK_ROOT")
        ?: envValue("ANDROID_HOME")
        ?: localPropsSdkDir
    val pinnedNdkDir: File? = sdkDir?.let { File(it, "ndk/${android.ndkVersion}") }
    val pinnedNdkPresent: Boolean = pinnedNdkDir != null && providers
        .fileContents(layout.projectDirectory.file(File(pinnedNdkDir, "source.properties").absolutePath))
        .asText
        .orNull != null
    val explicitNdkPath: String? = envValue("ANDROID_NDK_HOME")
        ?: envValue("ANDROID_NDK_ROOT")
    val resolvedNdkPath: String? = explicitNdkPath
        ?: pinnedNdkDir?.takeIf { pinnedNdkPresent }?.absolutePath

    if (fdroidBuild) {
        require(resolvedNdkPath != null) { "Install Android NDK ${android.ndkVersion}" }
        val revision = providers.fileContents(layout.projectDirectory.file(
            File(resolvedNdkPath, "source.properties").absolutePath
        )).asText.orNull?.let { Properties().apply { load(it.reader()) }.getProperty("Pkg.Revision") }
        require(revision == android.ndkVersion) {
            "F-Droid requires Android NDK ${android.ndkVersion}; found $revision"
        }
    }
    workingDir = rustDir.asFile
    inputs.dir(rustDir.dir("src")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(
        rustDir.file("Cargo.toml"),
        rustDir.file("Cargo.lock"),
        rustDir.file("rust-toolchain.toml"),
        rustDir.file(".cargo/config.toml"),
    ).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.property("abiFilters", abiFiltersList)
    inputs.property("ndkVersion", android.ndkVersion)
    inputs.property("isolatedZipInspection", isolatedZipInspection)
    inputs.property("androidNdkHome", resolvedNdkPath.orEmpty())
    outputDir.set(generatedJniLibsDir)
    if (resolvedNdkPath != null) {
        environment("ANDROID_NDK_HOME", resolvedNdkPath)
    }
    doFirst {
        val outDir = outputDir.get().asFile
        if (outDir.isDirectory) {
            outDir.walkBottomUp().filter { it.isFile && it.extension == "so" }.forEach { it.delete() }
        }
    }
    val cargoHome = envValue("CARGO_HOME") ?: File(
        providers.systemProperty("user.home").get(), ".cargo"
    ).absolutePath
    val cargoBin = File(cargoHome, "bin")
    if (fdroidBuild) {
        environment("PATH", cargoBin.absolutePath + File.pathSeparator +
            (envValue("PATH") ?: ""))
    }
    executable = if (fdroidBuild && File(cargoBin, "cargo").canExecute()) {
        File(cargoBin, "cargo").absolutePath
    } else "cargo"
    inputs.file(rootProject.layout.projectDirectory.file("gradle/cargo-ndk.version"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
    val buildIsolatedWorker = isolatedZipInspection
    argumentProviders.add(
        CommandLineArgumentProvider {
            listOf(
                "ndk",
                "-t", "arm64-v8a",
                "-t", "x86_64",
                "--platform", "26",
                "-o", outputDir.get().asFile.absolutePath,
                "build", "--release", "--lib", "--locked",
            ) + if (buildIsolatedWorker) listOf("--features", "isolated-zip-inspection") else emptyList()
        }
    )
}

androidComponents {
    beforeVariants(selector().withBuildType("release")) {
        // Diagnostic opt-outs and disposable test packages must never ship.
        if (!isolatedZipInspection || releaseGate || (prebuiltNative && prebuiltAbis.size != 2)) it.enable = false
    }
    onVariants { variant ->
        if (isolatedZipInspection) {
            variant.androidTest?.sources?.assets?.addGeneratedSourceDirectory(
                isolatedTestFixtures, IsolatedTestFixtures::outputDir
            )
        }
        if (!prebuiltNative) {
            variant.sources.jniLibs?.addGeneratedSourceDirectory(
                cargoBuildTask,
                CargoBuildTask::outputDir,
            )
        }
    }
}
