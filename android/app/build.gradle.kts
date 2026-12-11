import com.github.triplet.gradle.androidpublisher.ResolutionStrategy

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt.android)
    alias(libs.plugins.ksp)
    alias(libs.plugins.play.publisher)
}

// Set by the release workflow (.github/workflows/android-release.yml) from the
// triggering tag, e.g. "android-v1.2.3" -> "1.2.3". Absent locally and in CI's own
// PR/main workflow, where the static fallback below is fine -- nothing in those paths
// publishes anywhere. See "CI and release" in docs/design/android.md.
val releaseVersionName = System.getenv("ARCHIVIST_VERSION_NAME")

// Also set only by the release workflow, after it decodes the ANDROID_KEYSTORE_BASE64
// secret to a file. Its absence is what keeps `assembleRelease`/`bundleRelease` working
// (unsigned) for anyone building this module outside that one workflow.
val releaseKeystorePath = System.getenv("ANDROID_KEYSTORE_PATH")

android {
    namespace = "fr.enry.archivist"
    // 37.1: Compose 1.13 (compose-bom 2026.11) requires it.
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "fr.enry.archivist"
        minSdk = 28
        targetSdk = 36
        versionCode = 1
        versionName = releaseVersionName ?: "0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (releaseKeystorePath != null) {
            create("release") {
                storeFile = file(releaseKeystorePath)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            // R8: shrink, optimize, obfuscate. Without it the bundle carried ~49 MB of
            // DEX over five files; with it, ~6.6 MB in one. Play's DEX requirement
            // (from 2027-02-15) wants an app over 10 MB of DEX to show at least 25%
            // optimization coverage. Every library here ships its own consumer keep
            // rules; proguard-rules.pro holds anything the app itself needs. See
            // "Shrinking (R8)" in docs/design/android.md.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (releaseKeystorePath != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        // Release with the debug key, so CI can install the exact R8 output on a
        // managed device: the :smoketest module drives it from outside the app's
        // process, the only way to test a minified build without keep rules for the
        // test code itself. The suffix lets it sit beside a real install. Never
        // published: GPP acts on every non-debuggable variant, so `playConfigs` below
        // switches it off for this one (`:app:publishBundle` otherwise tried to
        // publish `fr.enry.archivist.minified` and failed with a 404).
        create("minified") {
            initWith(getByName("release"))
            applicationIdSuffix = ".minified"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }

    // See `minified` above: only `release` is ever published.
    playConfigs {
        register("minified") {
            enabled.set(false)
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests {
            // androidx.exifinterface's ExifInterface calls android.util.Log.isLoggable
            // in a static initializer; the bare android.jar stub throws for every
            // unmocked framework method by default, which would otherwise force
            // Robolectric just to construct the class. This AGP flag (not
            // Robolectric) makes unmocked stub methods return their default value
            // instead -- see ExifExtractorTest and android/AGENTS.md.
            isReturnDefaultValues = true
        }
        // The device plan step 2.16 runs instrumented tests against in CI --
        // `./gradlew :app:pixel2api30DebugAndroidTest` -- instead of a real emulator or
        // a third-party runner action. GitHub's standard 2-vCPU Linux runners have
        // hardware-accelerated Android virtualization; see the "Enable KVM" step in
        // .github/workflows/android-ci.yml.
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

    // gazetteer.bin is memory-mapped through AssetManager.openFd (ReverseGeocoder,
    // AssetGazetteerSource), which only works for an asset stored uncompressed. Play
    // compresses the download anyway; on the device this costs the raw ~5 MB once,
    // rather than a compressed copy in the APK plus an extracted copy on disk.
    androidResources {
        noCompress += "bin"
    }

    packaging {
        resources {
            // BouncyCastle (via :core:crypto) and jspecify both ship this OSGi manifest.
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
}

ksp {
    // Room schema JSON, one file per version — plan step 2.6's "migrations are
    // exported". Nothing to diff yet at version 1; this is what a future bump diffs
    // against.
    arg("room.schemaLocation", "$projectDir/schemas")
}

play {
    // GPP wires a real Play API call (to resolve the next versionCode) into every
    // release-variant build once the plugin is enabled -- not just the publish tasks --
    // so it must stay disabled unless credentials actually exist, or `assembleRelease`/
    // `bundleRelease` would break for anyone without Play access. Confirmed locally:
    // `enabled.set(true)` unconditionally makes even a plain `assembleRelease` fail
    // validating a nonexistent `serviceAccountCredentials` file.
    enabled.set(System.getenv("ANDROID_PUBLISHER_CREDENTIALS") != null)
    // Credentials come from that same env var (GPP's own documented convention: the
    // credentials file's *contents*, not a path to it -- confirmed locally against the
    // plugin's own parse-failure message) rather than `serviceAccountCredentials` here,
    // so nothing ever writes the secret to disk.
    track.set("internal")
    defaultToAppBundles.set(true)
    // Play's own current versionCode for this track, plus one -- avoids a manual bump
    // (and the merge-conflict-prone commit that goes with it) on every release. See
    // "CI and release" in docs/design/android.md.
    resolutionStrategy.set(ResolutionStrategy.AUTO)
}

dependencies {
    implementation(project(":core:crypto"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    debugImplementation(libs.androidx.ui.tooling)

    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(libs.hilt.android)
    implementation(libs.hilt.navigation.compose)
    ksp(libs.hilt.compiler)
    // Keeps Hilt's metadata reader in step with the Kotlin compiler; see libs.versions.toml.
    ksp(libs.kotlin.metadata.jvm)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.retrofit.core)
    implementation(libs.retrofit.kotlinx.serialization.converter)
    implementation(libs.okhttp.core)

    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.security.crypto)
    implementation(libs.androidx.credentials)
    implementation(libs.androidx.credentials.play.services.auth)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.paging)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.paging.runtime)
    implementation(libs.androidx.paging.compose)

    // AsyncImage + a Coil3 Fetcher hook for decrypting thumbnails on the fly — see
    // crypto/EncryptedImageFetcher.kt. Transitively pulls in coil-android, which is
    // where SingletonImageLoader.Factory (ArchivistApplication's hook) lives.
    implementation(libs.coil.compose)

    implementation(libs.androidx.exifinterface)

    // Video playback for a downloaded original -- see ui/detail/VideoPlayer.kt.
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.transformer)
    implementation(libs.androidx.media3.effect)

    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.androidx.work.testing)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.turbine)
    // DAO tests run as plain JVM unit tests against an in-memory database driven by
    // BundledSQLiteDriver, rather than Robolectric or an instrumented test — no
    // emulator/device in this build environment. See TestDatabase.kt for why a mocked
    // Context (mockito-kotlin) is enough to satisfy Room's builder here.
    testImplementation(libs.androidx.sqlite.bundled)
    testImplementation(libs.mockito.kotlin)
    testImplementation(libs.androidx.paging.testing)

    // Real-device instrumented tests — 2.4a's since-deleted KeystoreSpike started this,
    // plan step 2.10 made it permanent (Scanner/Thumbnailer/UploadWorker against a real
    // MediaStore, ImageDecoder and WorkManager). See androidTest/.../TestEntryPoint.kt
    // for how these reach the real app's Hilt-provided singletons without a full
    // hilt-android-testing setup (HiltTestApplication, @UninstallModules) — nothing
    // here needs to *replace* a production binding, only read/seed a few of them, so
    // the lighter EntryPointAccessors pattern ArchivistApplication.kt already uses for
    // its own onTrimMemory is enough.
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.hilt.android)
    kspAndroidTest(libs.hilt.compiler)
    kspAndroidTest(libs.kotlin.metadata.jvm)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.okhttp.mockwebserver)

    // Compose UI test harness -- createComposeRule()/performTouchInput() etc. Runs as
    // an ordinary instrumented test (JUnit4/AndroidJUnit4, same as the suite above), not
    // via Robolectric -- see the version catalog entry's own comment.
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    androidTestImplementation(libs.androidx.paging.runtime)
    androidTestImplementation(libs.androidx.paging.compose)
    // Hosts the Activity createComposeRule() launches under the hood; debug-only so it
    // never ships in a release APK.
    debugImplementation(libs.androidx.ui.test.manifest)
}

tasks.withType<Test> {
    useJUnitPlatform()

    // ReverseGeocoderTest reads the real gazetteer and the shared conformance vectors
    // straight from the repo, so a regenerated vectors.json needs no Kotlin change.
    // Declared as inputs too: otherwise Gradle calls the task UP-TO-DATE after the files
    // change (the same trap as :core:crypto's vectors, see android/AGENTS.md).
    val gazetteerBin = file("src/main/assets/gazetteer.bin")
    val gazetteerVectors = rootProject.file("../tools/gazetteer/vectors.json")
    inputs.file(gazetteerBin).withPropertyName("gazetteerBin").withPathSensitivity(PathSensitivity.NONE)
    inputs.file(gazetteerVectors).withPropertyName("gazetteerVectors").withPathSensitivity(PathSensitivity.NONE)
    systemProperty("archivist.gazetteer.bin", gazetteerBin.absolutePath)
    systemProperty("archivist.gazetteer.vectors", gazetteerVectors.absolutePath)

    // GeoPackTest reads tools/geopack/vectors.json and the synthetic fixture packs next to
    // it, the same way: from the repo, declared as inputs.
    val geopackDir = rootProject.file("../tools/geopack")
    inputs.file(geopackDir.resolve("vectors.json")).withPropertyName("geopackVectors").withPathSensitivity(PathSensitivity.NONE)
    inputs.dir(geopackDir.resolve("testdata")).withPropertyName("geopackFixture").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("archivist.geopack.dir", geopackDir.absolutePath)

    // AppDatabaseMigrationTest builds the old version's tables from Room's exported
    // schema JSON, so a migration is tested against the schema that actually shipped.
    val roomSchemas = file("schemas/fr.enry.archivist.data.local.db.AppDatabase")
    inputs.dir(roomSchemas).withPropertyName("roomSchemas").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("archivist.room.schemas", roomSchemas.absolutePath)
}
