plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 雲端編譯時：版本號 = 100 + 第幾次編譯（每次都會變大，App 才能判斷有沒有新版）
val runNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
// 固定的簽章金鑰（GitHub Secrets 提供）。每一版都用同一把金鑰簽，才能直接覆蓋安裝更新
val releaseKeystore = System.getenv("SIGNING_KEYSTORE")?.takeIf { file(it).exists() }

android {
    namespace = "com.example.vision"
    compileSdk = 35

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.example.vision"
        minSdk = 26
        targetSdk = 35
        versionCode = runNumber?.plus(100) ?: 7
        versionName = runNumber?.let { "0.9.$it" } ?: "0.9-local"
        // 檢查更新：公開的 repo，只放 APK（程式碼仍在私人 repo）
        buildConfigField("String", "UPDATE_REPO", "\"EnzoandDodo/vision-app-releases\"")

        ndk {
            // 只保留手機用的 ARM 版本，APK 比較小
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        create("release") {
            if (releaseKeystore != null) {
                storeFile = file(releaseKeystore)
                storeType = "pkcs12"
                storePassword = System.getenv("SIGNING_PASSWORD")
                keyAlias = "vision"
                keyPassword = System.getenv("SIGNING_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // 有固定金鑰就用它；沒有（例如自己電腦上編譯）就用 debug 金鑰，一樣能安裝，但不能覆蓋更新
            signingConfig = signingConfigs.getByName(if (releaseKeystore != null) "release" else "debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    // 聲音類別對照表（和網頁版共用）
    sourceSets["main"].assets.srcDir("../shared")
    androidResources {
        // 模型不要壓縮，才能直接 memory-map 載入
        noCompress += listOf("tflite", "task", "onnx")
    }
}

dependencies {
    val camerax = "1.4.1"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("androidx.camera:camera-video:$camerax")

    val litert = "1.0.1"
    implementation("com.google.ai.edge.litert:litert:$litert")
    implementation("com.google.ai.edge.litert:litert-gpu:$litert")
    implementation("com.google.ai.edge.litert:litert-gpu-api:$litert")

    // 遠端觀看（WebRTC）
    implementation("io.getstream:stream-webrtc-android:1.3.9")
    // 迎賓看板的 QR Code（只用編碼）
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")

    // 手勢辨識（Google MediaPipe，Apache-2.0）
    implementation("com.google.mediapipe:tasks-vision:1.0.0")
    // 說話字幕：sherpa-onnx（Apache-2.0，含 ONNX Runtime）；AAR 由 scripts/download_sherpa_aar.sh 下載
    implementation(files("libs/sherpa-onnx-1.12.40.aar"))
}
