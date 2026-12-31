plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.rpautomation.vseecast"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.rpautomation.vseecast"
        minSdk = 24
        targetSdk = 34
        versionCode = 5
        versionName = "1.4"
    }

    // One fixed key so every build (local or GitHub Actions) can update the
    // installed app without uninstalling it first. Sideload-only app.
    signingConfigs {
        create("shared") {
            storeFile = file("vseecast.keystore")
            storePassword = "vseecast"
            keyAlias = "vseecast"
            keyPassword = "vseecast"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("shared")
        }
        debug {
            signingConfig = signingConfigs.getByName("shared")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("androidx.annotation:annotation-experimental:1.4.1")
}
