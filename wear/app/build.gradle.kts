plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.atul.stepnudge"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.atul.stepnudge"
        minSdk = 30
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
        // The app is in English only, and only runs on real watches: leave out what the libraries bring for others.
        resourceConfigurations += "en"
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // Sideloaded onto one watch, so the debug key is fine.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures { compose = true }
    packaging {
        resources.excludes += listOf("kotlin/**", "META-INF/*.version", "META-INF/*.kotlin_module", "META-INF/**/LICENSE.txt", "DebugProbesKt.bin")
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Java's optimising compiler sometimes crashes on the simulated watch.
        unitTests.all { it.jvmArgs("-XX:TieredStopAtLevel=1") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.wear.compose:compose-material:1.4.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.health:health-services-client:1.1.0-alpha05")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.wear:wear:1.3.0") // ambient mode, so a catch-up stays on screen
    implementation("androidx.wear:wear-ongoing:1.0.0")
    implementation("com.google.guava:guava:31.1-android") // already pulled in by Health Services; R8 strips unused parts

    // Tests run on the computer against a simulated watch; see SimulatedWatch.kt.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
}
