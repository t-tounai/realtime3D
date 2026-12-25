plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// -Pemulator を付けると、エミュレーターで動く版(NPUなし)を作る。動作確認専用
val forEmulator = project.hasProperty("emulator")

android {
    namespace = "com.ttounai.realtime3d"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ttounai.realtime3d"
        minSdk = 31
        targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "0.1.$versionCode"
        ndk { abiFilters += if (forEmulator) "x86_64" else "arm64-v8a" }
    }

    // 毎回同じ鍵で署名して、上書きインストールできるようにする(テスト専用の鍵)
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    // NPU用のライブラリは、端末上にファイルとして取り出しておく必要がある
    packaging { jniLibs { useLegacyPackaging = true } }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // NPU用の3つは、Qualcommが動作確認した組み合わせにそろえる
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.30.0")
    if (!forEmulator) {
        implementation("com.qualcomm.qti:onnxruntime-android-qnn:2.9.0")
        implementation("com.qualcomm.qti:qnn-runtime:2.53.0")
    }
    // 移動しながらの記録で、位置と向きを知るために使う
    implementation("com.google.ar:core:1.48.0")
    testImplementation("junit:junit:4.13.2")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
}
