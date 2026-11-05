plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.emilgigov.threegs"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.emilgigov.threegs"
        minSdk = 30
        targetSdk = 34
        versionCode = 7
        versionName = "0.4.2"
    }

    // Output file is 3GS-<version>.apk instead of app-debug.apk.
    applicationVariants.all {
        outputs.all {
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName =
                "3GS-${versionName}${if (buildType.name == "debug") "-debug" else ""}.apk"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
}
