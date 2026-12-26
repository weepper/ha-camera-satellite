plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "fr.kakito.hacamerasatellite"
    compileSdk = 35

    defaultConfig {
        applicationId = "fr.kakito.hacamerasatellite"
        // Android 8.0 floor: the target for repurposed old phones.
        minSdk = 26
        // Intentionally 34, not 35: targetSdk 35 (Android 15) adds boot-time
        // foreground-service restrictions (a boot receiver may not start a
        // camera/microphone FGS), which breaks the always-on use case.
        // compileSdk stays 35 so we build against the newest APIs and guard
        // the newer ones at runtime. See README "Android-version quirks".
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    // Only non-platform runtime dependency: encrypted storage for the HA token.
    // No Google services, no Firebase, no analytics — LAN-local only.
    implementation(libs.androidx.security.crypto)

    testImplementation(libs.junit)
    // Real org.json on the JVM so payload-builder unit tests exercise the
    // same JSON code that runs on-device (android.jar stubs throw).
    testImplementation(libs.org.json)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
