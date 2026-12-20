import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val expectedAssets = mapOf(
    "gigaam_int8.onnx" to "920af7c7d9ac30ba738407fbbceac3041f2c271aec6df3445672a1df3fe6d610",
    "gigaam_int8.weights.pack" to "3d348a21852906a4d96efa556b653ca283338648ba42a5f8de4ed297a49dd91b",
    "vocab.txt" to "17079ba9b6c4e9fdb99075c6a3b191b7d8030354b2eca3d05c0cbd018d4fe428",
    "gigaam_vad.onnx" to "d1f2e2626681d7556b4668ef28e8c5b849c845c0be8e792fdf51d2f78d397e0e"
)

val verifyModelAssets = tasks.register("verifyModelAssets") {
    val assets = file("src/main/assets")
    inputs.property("hashes", expectedAssets)
    doLast {
        for ((name, expected) in expectedAssets) {
            val file = File(assets, name)
            check(file.isFile) { "Нет ассета модели: $name" }
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 20)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            check(actual == expected) { "SHA-256 не совпал для $name: $actual" }
        }
    }
}
tasks.named("preBuild") { dependsOn(verifyModelAssets) }

android {
    namespace = "pro.netcraze.stenograf"
    compileSdk = 36
    defaultConfig {
        applicationId = "pro.netcraze.stenograf"
        minSdk = 26
        targetSdk = 36
        versionCode = 3
        versionName = "0.1.2"
        ndk { abiFilters += providers.gradleProperty("stenografAbis").getOrElse("arm64-v8a").split(",").map { it.trim() }.filter { it.isNotEmpty() } }
    }
    androidResources { noCompress += listOf("pack") }
    signingConfigs {
        create("release") {
            val bundledFile = rootProject.file("private/signing.properties")
            val bundled = Properties().apply {
                if (bundledFile.isFile) bundledFile.inputStream().use { load(it) }
            }
            val envStore = System.getenv("STENOGRAF_KEYSTORE")
            val ks = envStore?.let { file(it) }
                ?: bundled.getProperty("storeFile")?.let { rootProject.file("private/$it") }
                ?: rootProject.file("private/stenograf-debug.keystore")
            val pw = System.getenv("STENOGRAF_KEYSTORE_PASSWORD") ?: bundled.getProperty("storePassword") ?: "android"
            if (ks.isFile) {
                storeFile = ks
                storePassword = pw
                keyAlias = System.getenv("STENOGRAF_KEY_ALIAS") ?: bundled.getProperty("keyAlias") ?: "stenograf"
                keyPassword = System.getenv("STENOGRAF_KEY_PASSWORD") ?: bundled.getProperty("keyPassword") ?: pw
            }
        }
    }
    buildTypes {
        getByName("release") {
            isDebuggable = false
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
        getByName("debug") {
            // Локальная отладочная сборка подписывается тем же ключом, что и release:
            // так её можно ставить поверх release без потери расшифровок и читать приватные файлы через run-as.
            if (rootProject.file("private/stenograf-debug.keystore").isFile || System.getenv("STENOGRAF_KEYSTORE") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
    buildFeatures { buildConfig = true; compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
    packaging {
        resources {
            excludes += listOf(
                "META-INF/*.kotlin_module", "META-INF/*.version", "DebugProbesKt.bin",
                "META-INF/DEPENDENCIES", "META-INF/INDEX.LIST", "META-INF/AL2.0", "META-INF/LGPL2.1"
            )
        }
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { it.maxHeapSize = "1g"; it.maxParallelForks = 1 }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.01.01")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.commonmark:commonmark:0.24.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.4.20")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.31.0")
    implementation("dev.ffmpegkit-maintained:ffmpeg-kit-audio:8.1.9")
    implementation("dev.ffmpegkit-maintained:yt-dlp-android:2.0.2")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.21.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
}
