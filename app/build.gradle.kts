plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.rimemcfly.musemultiaccountandroid"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.rimemcfly.musemultiaccountandroid"
        minSdk = 26
        targetSdk = 34
        // Bump on every published build so Android treats it as an
        // update and installs over the old version, keeping sign-ins.
        versionCode = 11
        versionName = "1.0.0"
    }

    signingConfigs {
        create("release") {
            // Fixed keystore committed with the project, so every build
            // (GitHub CI and local) has the same signature and installs
            // as an update over the previous version, keeping sign-ins
            // and settings. This is a personal project: the password is
            // in plain sight here on purpose, so anyone can rebuild the
            // same-signed APK. Do not reuse this key for anything else.
            storeFile = file("release.keystore")
            storePassword = "muse-multi-account"
            keyAlias = "muse"
            keyPassword = "muse-multi-account"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.webkit:webkit:1.11.0")
}
