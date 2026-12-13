import java.net.URI
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ---- 端末内認識ライブラリ sherpa-onnx（Apache-2.0）--------------------------
// 公式のGitHubリリースで配布されているAndroid用ライブラリ（.aar、約58MB）を
// ビルド時に取得する。大きなバイナリなのでリポジトリには入れない（.gitignore済み）。
// 取得したファイルはSHA-256で照合し、一致しなければビルドを止める。
// 版を上げるときは、下の版番号とSHA-256の両方を書き換えること。
val sherpaOnnxVersion = "2.0.4"
val sherpaOnnxSha256 = "1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc"
val sherpaOnnxUrl =
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/" +
        "v$sherpaOnnxVersion/sherpa-onnx-$sherpaOnnxVersion.aar"
val sherpaOnnxAar: File =
    layout.projectDirectory.file("libs/sherpa-onnx-$sherpaOnnxVersion.aar").asFile

fun sha256Of(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

val downloadSherpaOnnx by tasks.registering {
    description = "Downloads the sherpa-onnx Android library (.aar) and verifies its SHA-256."
    group = "build setup"
    val url = sherpaOnnxUrl
    val expectedSha256 = sherpaOnnxSha256
    val target = sherpaOnnxAar
    inputs.property("url", url)
    inputs.property("sha256", expectedSha256)
    outputs.file(target)
    doLast {
        if (target.isFile && sha256Of(target) == expectedSha256) return@doLast
        target.parentFile.mkdirs()
        val partial = File(target.path + ".part")
        logger.lifecycle("Downloading $url")
        URI(url).toURL().openStream().use { input ->
            partial.outputStream().use { output -> input.copyTo(output) }
        }
        val actual = sha256Of(partial)
        if (actual != expectedSha256) {
            partial.delete()
            throw GradleException(
                "sherpa-onnx .aar SHA-256 mismatch (expected $expectedSha256, got $actual)"
            )
        }
        target.delete()
        if (!partial.renameTo(target)) {
            throw GradleException("Could not move ${partial.name} to ${target.name}")
        }
    }
}

android {
    namespace = "org.eu.ankodayo.musewalkietalkie"
    compileSdk = 34

    defaultConfig {
        applicationId = "org.eu.ankodayo.musewalkietalkie"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0-prototype"
        vectorDrawables {
            useSupportLibrary = true
        }
        // 端末内認識のネイティブライブラリは arm64 だけを同梱する（APKを小さく保つため）。
        // そのため、このAPKは64bitのARM端末専用になる（最近のAndroidスマートフォンは該当）。
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // Fixed signing key (CI: restored from GitHub Secrets into KEYSTORE_PATH etc.).
    // When the env vars are absent (local builds, secrets not yet registered),
    // fall back to the default debug signing so builds keep working.
    signingConfigs {
        val keystorePath = System.getenv("KEYSTORE_PATH")
        if (!keystorePath.isNullOrBlank() && file(keystorePath).exists()) {
            create("fixed") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
                storeType = "PKCS12"
            }
        }
    }

    buildTypes {
        debug {
            signingConfigs.findByName("fixed")?.let { signingConfig = it }
        }
        release {
            signingConfigs.findByName("fixed")?.let { signingConfig = it }
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // sherpa-onnxのC/C++向けライブラリは、Kotlinから使うぶんには不要なので同梱しない。
        jniLibs {
            excludes += setOf("**/libsherpa-onnx-c-api.so", "**/libsherpa-onnx-cxx-api.so")
        }
    }
}

dependencies {
    // Core / lifecycle
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.4")
    implementation("androidx.activity:activity-compose:1.9.1")
    // Compose (BOM管理)
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    // WebView拡張（ページからの通知の送信元を制限する addWebMessageListener 用。Apache-2.0）
    implementation("androidx.webkit:webkit:1.11.0")
    // 端末内で動く音声認識（sherpa-onnx、Apache-2.0。内部で ONNX Runtime＝MIT を使用）。
    // ビルド時に downloadSherpaOnnx が取得・照合したファイルを使う。
    implementation(files(sherpaOnnxAar).builtBy(downloadSherpaOnnx))
    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
