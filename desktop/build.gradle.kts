plugins {
    id("com.android.application")
}

val auraaslTargetSdk = (project.findProperty("auraaslTargetSdk") as? String ?: "28").toInt()

android {
    namespace = "com.AuraASL.desktop"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.AuraASL.desktop"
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
            // 和核心 / 终端用同一把 debug key 签名
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}
