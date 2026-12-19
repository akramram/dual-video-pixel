plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.kurulabs.dualvideopixel"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.kurulabs.dualvideopixel"
        // concurrent camera IDs (getConcurrentCameraIds) need API 30
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
        // 64-bit ARM only: MediaPipe adds about 15 to 20 MB of native code per ABI. Phones with concurrent cameras are 64-bit, and emulators have none.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    // MediaPipe maps the segmentation model straight from the APK.
    androidResources {
        noCompress += "tflite"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    // Person segmentation for the cutout PiP (the only third-party dependency).
    implementation(libs.mediapipe.tasks.vision)
}
