plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "dev.voltra"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "dev.voltra"
        minSdk = 24
        targetSdk = 36
        versionCode = 3
        versionName = "1.2.0"
        // The launcher label; builds not signed with the release key replace it (see buildTypes).
        manifestPlaceholders["appLabel"] = "@string/app_name"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    val releaseKeystoreFile = System.getenv("KEYSTORE_PATH")
        ?.takeIf { it.isNotBlank() }
        ?.let(::file)
        ?.takeIf { it.isFile }
    val signReleaseWithDebugKey = providers.gradleProperty("voltra.signReleaseWithDebugKey")
        .map { it.isEmpty() || it.toBoolean() }
        .getOrElse(false)

    signingConfigs {
        create("release") {
            if (releaseKeystoreFile != null) {
                storeFile = releaseKeystoreFile
            }
            storePassword = System.getenv("STORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")?.takeIf { it.isNotBlank() } ?: "upload"
            keyPassword = System.getenv("KEY_PASSWORD")
        }
    }

    // A build that is not signed with the release key is a different app, "Voltra (debug)" (dev.voltra.debug):
    // it installs beside a release install and never takes its place or blocks its next update.
    // CONTRIBUTING.md, "Debug builds".
    val debugApplicationIdSuffix = ".debug"
    val debugVersionNameSuffix = "-debug"
    val debugAppLabel = "Voltra (debug)"

    buildTypes {
        debug {
            applicationIdSuffix = debugApplicationIdSuffix
            versionNameSuffix = debugVersionNameSuffix
            manifestPlaceholders["appLabel"] = debugAppLabel
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (releaseKeystoreFile != null) {
                signingConfig = signingConfigs.getByName("release")
            } else if (signReleaseWithDebugKey) {
                signingConfig = signingConfigs.getByName("debug")
                applicationIdSuffix = debugApplicationIdSuffix
                versionNameSuffix = debugVersionNameSuffix
                manifestPlaceholders["appLabel"] = debugAppLabel
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }
}

// Screenshot tests (ImportScreenshotsTest) only render when CI passes -Pvoltra.screenshotDir=<dir>; the frames are
// written there and uploaded as an artifact. Without it they are skipped, so an ordinary test run writes nothing.
tasks.withType<Test>().configureEach {
    val screenshotDir = providers.gradleProperty("voltra.screenshotDir").orNull
    if (screenshotDir != null) {
        systemProperty("voltra.screenshotDir", screenshotDir)
        systemProperty("roborazzi.test.record", "true")
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.kotlinx.coroutines.android)

    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
