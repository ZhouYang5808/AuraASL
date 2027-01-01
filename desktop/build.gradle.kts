plugins {
    id("com.android.application")
}

val auraaslTargetSdk = (project.findProperty("auraaslTargetSdk") as? String ?: "28").toInt()

android {
    namespace = "com.AuraASL.desktop"
    compileSdk = 34
    ndkVersion = "26.1.10909125"

    defaultConfig {
        applicationId = "com.AuraASL.desktop"
        minSdk = 26
        targetSdk = auraaslTargetSdk
        versionCode = 19
        versionName = "1.18"
        ndk {
            abiFilters.clear()
            abiFilters.add("arm64-v8a")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    buildFeatures {
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        getByName("debug") { isMinifyEnabled = false }
        getByName("release") {
            isMinifyEnabled = false
            // 和核心 / 终端用同一把 debug key 签名（BIND_CORE 是签名级权限）
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation(project(":browserlib"))
}
