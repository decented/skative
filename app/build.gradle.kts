import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// Release signing material is owned by whoever runs the release, not by this
// repo -- it is never committed (see docs/RELEASING.md). ~/.skative-release/
// keystore.properties supplies it locally when present, with keys
//   storeFile=<absolute path to the .jks>
//   storePassword=...
//   keyAlias=...
//   keyPassword=...
// When the file is absent (every machine that isn't the release rig), the
// release build type falls back to the debug signing config below so
// `assembleRelease` still succeeds -- it just produces a debug-signed APK,
// same as `assembleDebug`, rather than failing the build.
val keystorePropertiesFile = file(System.getProperty("user.home")).resolve(".skative-release/keystore.properties")
val keystoreProperties = Properties()
val hasReleaseKeystore = keystorePropertiesFile.exists()
if (hasReleaseKeystore) {
    keystoreProperties.load(FileInputStream(keystorePropertiesFile))
} else {
    logger.warn(
        "skative: {} not found -- assembleRelease will fall back to the debug signing config. " +
            "See docs/RELEASING.md to generate a release keystore.",
        keystorePropertiesFile,
    )
}

// One source of truth for trick ids: the catalogue JSON lives at the repo root
// and is copied into the APK's assets at build time rather than duplicated.
val catalogueAssets = layout.buildDirectory.dir("generated/catalogueAssets")

val copyCatalogue = tasks.register<Sync>("copyCatalogue") {
    from(rootProject.layout.projectDirectory.dir("catalogue")) {
        include("*.json")
        // The spots and parks seed (decisions-v0.2 §12). Whatever lands in
        // catalogue/spots/ ships: the files are generated from OpenStreetMap
        // and hand-curated separately from this build, so the task names the
        // directory rather than the files, and their ODbL attribution rides
        // along beside them.
        include("spots/*.json")
        include("spots/ATTRIBUTION.md")
        // The town list behind "Choose a town" (docs/plans/2026-09-30-directory-location.md);
        // its attribution is in spots/ATTRIBUTION.md, shipped above.
        include("places/*.json")
        exclude("schema.json")
    }
    into(catalogueAssets.map { it.dir("catalogue") })
}

android {
    namespace = "dev.forgesworn.skative"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.forgesworn.skative"
        minSdk = 29
        targetSdk = 36
        versionCode = 21
        versionName = "0.5.3"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // Debug keeps x86_64 so the emulator still runs it.
            ndk {
                abiFilters += listOf("arm64-v8a", "x86_64")
            }
        }
        release {
            // Every phone we ship to is arm64; x86_64 is emulator-only and
            // cost ~15 MB of download. A release APK will not install on an
            // x86_64 emulator.
            ndk {
                abiFilters += "arm64-v8a"
            }
            // Kept debuggable for dogfooding: no obfuscation to fight through
            // when a rider's crash needs a real stack trace. Revisit once
            // Skative has real users to keep out.
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Use the release keystore when ~/.skative-release/keystore.properties
            // is present (the release rig); otherwise fall back to the debug
            // signing config (the AGP default, backed by the SDK's own
            // ~/.android/debug.keystore) so the build never fails on a machine
            // that doesn't hold the release key -- see the warning above.
            signingConfig = if (hasReleaseKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        // Compress native libs and dex inside the APK. AGP's default for
        // minSdk >= 28 is to store both uncompressed (so the OS can map them
        // straight from the APK), which made the sideloaded download ~101 MB.
        // Compressed, it is ~29 MB. Trade-off: libs are extracted to disk at
        // install (extractNativeLibs=true) and dex is decompressed at install.
        jniLibs { useLegacyPackaging = true }
        dex { useLegacyPackaging = true }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            // ~1.2 MB of Picnic (post-quantum signature) parameter tables from
            // bcprov. We only use the lightweight crypto API (HKDF, HMAC,
            // SHA-1/256, ChaCha20); nothing loads Picnic.
            excludes += "org/bouncycastle/pqc/crypto/picnic/**"
        }
    }

    sourceSets.getByName("main") {
        assets.srcDir(catalogueAssets)
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    testOptions {
        unitTests {
            // Robolectric needs the merged resources and a real Android
            // framework to hand Room: the database tests run in `test`
            // rather than `androidTest` because there is no device in CI.
            isIncludeAndroidResources = true
        }
    }
}

// Room writes the schema of every version it compiles into app/schemas, and
// those files are committed. They are what makes a migration reviewable --
// the diff of a bump is the diff of its JSON -- and what a future
// MigrationTestHelper would read.
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

kotlin {
    jvmToolchain(21)
}

tasks.withType<com.android.build.gradle.tasks.MergeSourceSetFolders>().configureEach {
    dependsOn(copyCatalogue)
}

// The release variant additionally runs several lint-vital tasks over the
// merged assets (report-model, analyze, ...), and `lint` runs the same
// family for debug (generateDebugLintReportModel, lintAnalyzeDebug, ...),
// none of which -- unlike MergeSourceSetFolders above -- pick up
// copyCatalogue's output as an implicit input. The first was not hit by
// assembleDebug, so it went unnoticed until the first real assembleRelease
// (docs/RELEASING.md); the second made `test assembleDebug lint` fail in one
// invocation with a task-ordering error.
tasks.matching { it.name.contains("lint", ignoreCase = true) }.configureEach {
    dependsOn(copyCatalogue)
}

// See the matching comment in protocol/build.gradle.kts: /tmp on this machine
// is noexec, which breaks the secp256k1 JNI loader's default extraction dir.
tasks.withType<Test>().configureEach {
    val nativeTmpDir = layout.buildDirectory.dir("native-tmp").get().asFile
    doFirst { nativeTmpDir.mkdirs() }
    systemProperty("java.io.tmpdir", nativeTmpDir.absolutePath)
}

dependencies {
    implementation(project(":protocol"))
    implementation(project(":core"))
    implementation("dev.forgesworn:signet-contacts:0.1.0")

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.work.runtime.ktx)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.coil.compose)

    // MapLibre Native, for §18d's map view. Pinned rather than ranged: a map
    // renderer that changed under us between builds would change what a rider
    // sees with no commit to point at. The style it renders is a Settings
    // row, not a compiled-in server (§18d), and tiles are fetched only while
    // the map is on screen.
    implementation(libs.maplibre.android.sdk)

    implementation(libs.androidx.room.runtime.ksp2)
    implementation(libs.androidx.room.ktx.ksp2)
    ksp(libs.androidx.room.compiler.ksp2)

    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.transformer)

    implementation(libs.zxing.core)
    implementation(libs.zxing.android.embedded)

    implementation(libs.bouncycastle.provider)
    implementation(libs.secp256k1.jni.android)
    testRuntimeOnly(libs.secp256k1.jni.jvm.linux)

    testImplementation(libs.junit)
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    // The database tests: a real Room implementation on the JVM, which is
    // what makes "the segments survive this write" a test rather than a
    // reading of the SQL.
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation(libs.androidx.room.testing.ksp2)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.espresso.core)
}
