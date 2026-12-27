plugins {
    id("com.android.library")
}

android {
    namespace = "com.AuraASL.browser.core"
    compileSdk = 34

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets {
        getByName("main") {
            java.setSrcDirs(listOf("../browser/src/main/java"))
            assets.setSrcDirs(listOf("../browser/src/main/assets"))
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    api("androidx.webkit:webkit:1.16.0")
}
