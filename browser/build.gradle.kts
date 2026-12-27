plugins {
    id("com.android.application")
}

val auraaslTargetSdk = (project.findProperty("auraaslTargetSdk") as? String ?: "28").toInt()

android {
    namespace = "com.AuraASL.browser"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.AuraASL.browser"
        minSdk = 26
        targetSdk = auraaslTargetSdk
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        getByName("debug") { isMinifyEnabled = false }
        getByName("release") {
            isMinifyEnabled = false
            // 与核心 / 终端 / 桌面同一把 debug key 签名，可覆盖安装
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.webkit:webkit:1.12.1")
}
