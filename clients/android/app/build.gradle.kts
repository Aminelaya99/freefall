plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.freefall.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.freefall.android"
        // Android 11: AccessibilityService.takeScreenshot, the screen the agent sees.
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.3.0"
    }

    signingConfigs {
        // A release APK signed with a keystore from the environment when one is
        // given (CI secrets), else with the debug key so it installs anywhere.
        create("release") {
            val path = System.getenv("FREEFALL_KEYSTORE")
            if (path != null && file(path).exists()) {
                storeFile = file(path)
                storePassword = System.getenv("FREEFALL_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("FREEFALL_KEY_ALIAS")
                keyPassword = System.getenv("FREEFALL_KEY_PASSWORD")
            } else {
                val debug = getByName("debug")
                storeFile = debug.storeFile
                storePassword = debug.storePassword
                keyAlias = debug.keyAlias
                keyPassword = debug.keyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    // org.json on the JVM for unit tests (Android has its own at run time).
    testImplementation("org.json:json:20240303")
}
