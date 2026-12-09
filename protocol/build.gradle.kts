import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

// Deliberately no Android dependencies: pure JVM so the crypto and NIP vector
// suite stays fast, and so :core / a future iOS (KMP) port can reuse it.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// secp256k1-kmp-jni-jvm only publishes a JVM 21+ variant. Raise just the test
// compilation's target so the test classpath can resolve it; the module's own
// compiled output, and everything :app and :core consume, stays at JVM 17.
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}
tasks.named<JavaCompile>("compileTestJava") {
    sourceCompatibility = JavaVersion.VERSION_21.toString()
    targetCompatibility = JavaVersion.VERSION_21.toString()
}

dependencies {
    api(libs.secp256k1.core)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.bouncycastle.provider)

    // The JNI-backed secp256k1 implementation, supplied at runtime. On Android
    // the consumer (:app) swaps in secp256k1-kmp-jni-android instead. See the
    // comment on secp256k1-jni-jvm-linux in libs.versions.toml for why the
    // OS-specific classifier is needed rather than the bare artifact.
    testRuntimeOnly(libs.secp256k1.jni.jvm.linux)
    testImplementation(libs.junit)
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.serialization.json)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnit()
    testLogging {
        events("passed", "failed", "skipped")
    }
    // The secp256k1 JNI loader extracts its native library into
    // java.io.tmpdir and dlopen()s it from there. This machine mounts /tmp
    // noexec, which makes that mmap(PROT_EXEC) fail with "failed to map
    // segment from shared object" — point it at a directory under build/
    // instead, which lives on a normal (exec-allowed) filesystem.
    val nativeTmpDir = layout.buildDirectory.dir("native-tmp").get().asFile
    doFirst { nativeTmpDir.mkdirs() }
    systemProperty("java.io.tmpdir", nativeTmpDir.absolutePath)
}
