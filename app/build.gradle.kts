plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.amader.dialing"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.amader.dialing"
        minSdk = 26
        targetSdk = 35
        versionCode = 62
        versionName = "1.6.7"
        // Current distribution target is the attached Samsung ARM64 device.
        // Avoid packaging unused x86/32-bit native SIP binaries.
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint {
        // Offline builds cannot resolve lint-gradle; online builds still run
        // the full release lint gate.
        checkReleaseBuilds = !gradle.startParameter.isOffline
    }
    signingConfigs {
        create("release") {
            val releaseStore = System.getenv("SHTALK_RELEASE_KEYSTORE")
            if (!releaseStore.isNullOrBlank()) {
                storeFile = file(releaseStore)
                storePassword = System.getenv("SHTALK_RELEASE_STORE_PASSWORD")
                    ?: error("SHTALK_RELEASE_STORE_PASSWORD is required with SHTALK_RELEASE_KEYSTORE")
                keyAlias = System.getenv("SHTALK_RELEASE_KEY_ALIAS")
                    ?: error("SHTALK_RELEASE_KEY_ALIAS is required with SHTALK_RELEASE_KEYSTORE")
                keyPassword = System.getenv("SHTALK_RELEASE_KEY_PASSWORD")
                    ?: error("SHTALK_RELEASE_KEY_PASSWORD is required with SHTALK_RELEASE_KEYSTORE")
            } else {
                // Interim distribution signs with the existing debug key so
                // installed users keep update compatibility. Set the four
                // environment variables above for a real upload keystore.
                storeFile = file("${System.getProperty("user.home")}/.android/debug.keystore")
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }
    buildTypes {
        release {
            // Never ship a debuggable build. Signing is explicit so a release
            // APK cannot silently carry a different key than the staged build.
            isDebuggable = false
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("release")
        }
    }
}

dependencies {
    implementation("androidx.core:core:1.13.1")
    implementation("org.linphone:linphone-sdk-android:5.4.129")
    testImplementation("junit:junit:4.13.2")
}
