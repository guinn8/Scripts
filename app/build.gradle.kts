plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val buildNum = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1

android {
    namespace = "ca.guinn.sunshine"
    compileSdk = 35

    defaultConfig {
        applicationId = "ca.guinn.sunshine"
        minSdk = 26
        targetSdk = 35
        versionCode = buildNum
        versionName = "0.1.$buildNum"
    }

    signingConfigs {
        create("shared") {
            storeFile = rootProject.file("keystore/sunshine.jks")
            storePassword = "sunshine"
            keyAlias = "sunshine"
            keyPassword = "sunshine"
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("shared")
        }
        getByName("debug") {
            signingConfig = signingConfigs.getByName("shared")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}
