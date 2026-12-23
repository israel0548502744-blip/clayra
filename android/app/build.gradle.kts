plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// CI passes the workflow run number, so every published APK has a higher versionCode
// and the in-app updater can tell which build is newer.
val buildNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "com.triposr.mobile"
    compileSdk = 35
    // Native code (src/main/cpp: meshoptimizer + JNI). The NDK preinstalled on GitHub's ubuntu-24.04
    // runner (its default), so CI doesn't download one.
    ndkVersion = "27.3.13750724"

    defaultConfig {
        applicationId = "com.triposr.mobile"
        minSdk = 33
        targetSdk = 35
        versionCode = buildNumber
        // The name people see (store, "what's new"); bump it with each release to the store.
        versionName = "1.0"
        ndk {
            abiFilters += "arm64-v8a"
            // The CI stress test runs on an x86_64 emulator (-PqaAbi=x86_64); phones never get it.
            (findProperty("qaAbi") as String?)?.let { abiFilters += it }
        }
    }

    // github: the test build (APK from GitHub, self-updater, public test key, old package id so
    // installed copies and their downloaded models stay). play: the store build (AAB, no
    // self-updater, signed with the private upload key; Google re-signs it with the app key).
    flavorDimensions += "channel"
    productFlavors {
        create("github") {
            dimension = "channel"
            // This branch builds Clayra, a separate app with its own id and key, so it installs next to
            // Sculpzy and shares nothing with it.
            applicationId = "com.clayra.app"
            buildConfigField("boolean", "STORE", "false")
            buildConfigField("boolean", "LAB", "true")
        }
        create("play") {
            dimension = "channel"
            applicationId = "com.sculpzy.app"
            buildConfigField("boolean", "STORE", "true")
            buildConfigField("boolean", "LAB", "false")
        }
    }

    signingConfigs {
        // Clayra's own test key (the github flavor on this branch): not Sculpzy's, so Android treats
        // it as a different developer's app. Public like the key above: never for a store.
        create("clayra") {
            storeFile = file("../keystore/clayra.jks")
            storePassword = "clayra"
            keyAlias = "clayra"
            keyPassword = "clayra"
        }
        // The upload key comes only from CI secrets (UPLOAD_KEYSTORE_B64 decoded to this path).
        System.getenv("UPLOAD_KEYSTORE_PATH")?.let { path ->
            create("upload") {
                storeFile = file(path)
                storePassword = System.getenv("UPLOAD_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("UPLOAD_KEY_ALIAS") ?: "upload"
                keyPassword = System.getenv("UPLOAD_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    // Per flavor, not per build type (a build type's key would win over the flavor's).
    productFlavors.getByName("github").signingConfig = signingConfigs.getByName("clayra")
    productFlavors.getByName("play").signingConfig = signingConfigs.findByName("upload")

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            // Also preinstalled on the runner (Android SDK cmake packages: 3.31.5, 4.1.2).
            version = "3.31.5"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources { noCompress += listOf("onnx") }
    packaging {
        // QNN libraries must be extracted to disk so the Hexagon skeleton libraries can be found.
        jniLibs {
            useLegacyPackaging = true
            // Hexagon versions older than Snapdragon 8 Gen 2 (V73) and the legacy DSP backend.
            excludes += listOf(
                "**/libQnnHtpV66*", "**/libQnnHtpV68*", "**/libQnnHtpV69*",
                "**/libQnnDsp*",
            )
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.systemProperty("roborazzi.test.record", "true"); it.maxHeapSize = "3g"
                // CI builds the native library for the host too (check-branch.yml), so the JVM tests
                // also run the native simplifier; without it those tests are skipped.
                System.getenv("CLAYRA_HOST_LIB")?.let { dir -> it.systemProperty("java.library.path", dir) }
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // QR code encoder for the QR plate (Apache-2.0).
    implementation("com.google.zxing:core:3.5.3")
    // ONNX Runtime with the Qualcomm QNN execution provider (pulls in com.qualcomm.qti:qnn-runtime).
    // That one is arm64 only: the emulator test (-PqaAbi=x86_64) takes the plain build of the same version.
    implementation(if (findProperty("qaAbi") == "x86_64") "com.microsoft.onnxruntime:onnxruntime-android:1.29.0"
        else "com.microsoft.onnxruntime:onnxruntime-android-qnn:1.29.0")
    // QNN libraries matching the QAIRT version (2.51) that compiles the NPU pack in CI
    // (onnxruntime-qnn 2.7.0); a context binary needs a runtime at least as new as its compiler.
    implementation("com.qualcomm.qti:qnn-runtime:2.51.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")

    // Screenshot tests (Robolectric + Roborazzi): render every screen on the JVM in CI.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.32.2")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.32.2")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
