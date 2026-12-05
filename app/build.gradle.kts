plugins {
    id("com.android.application")
}

android {
    namespace = "io.github.athenaguard"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.athenaguard"
        minSdk = 31
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
    }
}

dependencies {
    compileOnly("de.robv.android.xposed:api:82")
}
