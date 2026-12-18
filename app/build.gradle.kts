plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.vision"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.vision"
        minSdk = 26
        targetSdk = 35
        versionCode = 7
        versionName = "0.8-NNAPI"

        ndk {
            // 只保留手機用的 ARM 版本，APK 比較小
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // 用 debug 金鑰簽名，讓 release 版也能直接安裝
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    androidResources {
        // 模型不要壓縮，才能直接 memory-map 載入
        noCompress += listOf("tflite", "task")
    }
}

dependencies {
    val camerax = "1.4.1"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    val litert = "1.0.1"
    implementation("com.google.ai.edge.litert:litert:$litert")
    implementation("com.google.ai.edge.litert:litert-gpu:$litert")
    implementation("com.google.ai.edge.litert:litert-gpu-api:$litert")

    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")

    // 手勢辨識（Google MediaPipe，Apache-2.0）
    implementation("com.google.mediapipe:tasks-vision:1.0.0")
}
