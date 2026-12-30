plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.tg_asr"
    compileSdk {
        version = release(37)
    }
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.example.tg_asr"
        minSdk = 28
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        // libtinyasr.a is built for arm64 only (scripts/build_tinyasr.ps1): run on a real arm64 phone
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            optimization {
                enable = true
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    // stored uncompressed in the APK so the native side can read them in place (no copy, no unzip into RAM)
    androidResources {
        noCompress += listOf("tzf", "onnx")
    }
}
