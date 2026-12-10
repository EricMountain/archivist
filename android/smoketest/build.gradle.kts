// Smoke test for the R8 output. The app's own androidTest suite runs against the
// debug build, so a keep rule R8 needed and didn't get would pass every CI check and
// break only in the release users install. This module installs the `minified` build
// type (release + R8, debug-signed; see app/build.gradle.kts) and drives it with
// UiAutomator from a separate process: self-instrumenting, so the app runs exactly as
// shipped and the test needs no keep rules of its own. CI runs it on the same managed
// device as the app's suite. See "Shrinking (R8)" in docs/design/android.md.
plugins {
    alias(libs.plugins.android.test)
}

android {
    namespace = "fr.enry.archivist.smoketest"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        minSdk = 28
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The app's applicationId plus the `minified` build type's suffix.
        testInstrumentationRunnerArguments["targetPackage"] = "fr.enry.archivist.minified"
    }

    buildTypes {
        create("minified") {
            // Only the app variant is minified; the test APK itself never is.
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }

    targetProjectPath = ":app"
    experimentalProperties["android.experimental.self-instrumenting"] = true

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        managedDevices {
            localDevices {
                create("pixel2api30") {
                    device = "Pixel 2"
                    apiLevel = 30
                    systemImageSource = "aosp-atd"
                }
            }
        }
    }
}

// Testing the debug build is the app's own androidTest suite's job.
androidComponents {
    beforeVariants { it.enable = it.buildType == "minified" }
}

dependencies {
    implementation(libs.androidx.test.ext.junit)
    implementation(libs.androidx.test.runner)
    implementation(libs.androidx.test.uiautomator)
    implementation(libs.junit)
}
