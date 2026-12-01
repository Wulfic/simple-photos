plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.simplephotos"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.simplephotos"
        minSdk = 26
        targetSdk = 34
        versionCode = 137
        versionName = "1.7.1"
        testInstrumentationRunner = "com.simplephotos.HiltTestRunner"
    }

    // ── Release signing (CI-driven) ──────────────────────────────────────
    // Populated only when ALL four env vars are set (the GitHub Actions
    // release workflow decodes a base64 keystore secret to a file before
    // invoking gradle). Local developers don't need to set anything — the
    // debug keystore is used automatically (see buildTypes.release below).
    val ksFile      = System.getenv("ANDROID_KEYSTORE_FILE")
    val ksPassword  = System.getenv("ANDROID_KEYSTORE_PASSWORD")
    val keyAlias    = System.getenv("ANDROID_KEY_ALIAS")
    val keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
    val hasReleaseSigning = !ksFile.isNullOrBlank() && !ksPassword.isNullOrBlank() &&
        !keyAlias.isNullOrBlank() && !keyPassword.isNullOrBlank() &&
        file(ksFile).exists()
    if (hasReleaseSigning) {
        signingConfigs {
            create("release") {
                storeFile = file(ksFile!!)
                storePassword = ksPassword
                this.keyAlias = keyAlias
                this.keyPassword = keyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Use release keystore in CI; fall back to debug keystore so
            // local `assembleRelease` builds still produce an installable APK.
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        // Needed so the About screen can read VERSION_NAME/VERSION_CODE from
        // BuildConfig instead of a hardcoded string that never tracked the
        // bump-version script (AGP 8+ defaults buildConfig to false).
        buildConfig = true
    }

    testOptions {
        unitTests {
            // android.util.Log is a stub in android.jar that THROWS when a JVM
            // unit test calls it. Every recovery path in this codebase logs
            // before degrading, so without this a test that exercises one dies
            // on the log line instead of asserting the recovery — which is the
            // half worth testing. Returning defaults makes Log a no-op there.
            isReturnDefaultValues = true
            // Robolectric compose tests (N6/N12) host a ComponentActivity, which
            // needs the merged manifest + resources on the unit-test classpath.
            isIncludeAndroidResources = true
        }
    }
}

// kspDebugKotlin is 58s of a ~90s one-line-change rebuild — it dominates every
// other task combined. Hilt's aggregating processor is the reason: without this
// flag it re-inspects the whole compile classpath, so editing a comment in one
// ViewModel invalidates all of it. The aggregating task isolates that step into
// its own incremental unit. Measure kspDebugKotlin in a --profile report before
// changing this, not the wall clock — daemon startup swamps the signal.
hilt {
    enableAggregatingTask = true
}

// The androidTest KSP task and the main-variant KSP task mkdir into overlapping
// generated-source trees. On Windows two workers racing that mkdirs lose to each
// other and KSP dies with "failed to make parent directories". This used to be
// papered over with org.gradle.workers.max=1, which serialised the whole build
// to fix two tasks; ordering just those two costs nothing and leaves the other
// ~40 tasks free to run in parallel. mustRunAfter (not dependsOn) so building
// only one of them never drags in the other.
tasks.matching { it.name.startsWith("ksp") && it.name.contains("AndroidTest") }
    .configureEach {
        mustRunAfter(tasks.matching {
            it.name.startsWith("ksp") && !it.name.contains("AndroidTest")
        })
    }

dependencies {
    // Compose
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.tooling.preview)
    implementation(libs.compose.icons)
    implementation(libs.activity.compose)
    debugImplementation(libs.compose.tooling)

    // Hilt
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.navigation.compose)
    implementation(libs.hilt.work)
    ksp(libs.hilt.work.compiler)

    // Room
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // WorkManager
    implementation(libs.work.runtime)

    // Network
    implementation(libs.retrofit)
    implementation(libs.retrofit.gson)
    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)

    // Image loading
    implementation(libs.coil.compose)
    implementation(libs.coil.video)
    implementation(libs.coil.gif)
    implementation(libs.coil.svg)
    implementation(libs.aom.avif)

    // Media3 / ExoPlayer
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.media3.session)
    implementation(libs.media3.datasource)
    implementation(libs.media3.datasource.okhttp)

    // Navigation
    implementation(libs.navigation.compose)

    // DataStore
    implementation(libs.datastore.preferences)

    // Security
    implementation(libs.security.crypto)

    // EXIF
    implementation(libs.exifinterface)

    // Permissions
    implementation(libs.accompanist.permissions)

    // Biometric
    implementation(libs.biometric)

    // Crypto
    implementation(libs.bouncycastle)

    // QR Code
    implementation(libs.zxing.core)

    // Lifecycle
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)

    // Core
    implementation(libs.core.ktx)

    // Local unit tests
    testImplementation("junit:junit:4.13.2")
    // org.json ships in android.jar as stubs that throw when called from a JVM
    // unit test, so the album-manifest format — the entire cross-platform
    // contract with the web client — would be untestable without a real
    // implementation on the test classpath. Test-only: the device uses the
    // platform's.
    testImplementation("org.json:json:20240303")
    // Compose on the JVM (N12): without these no unit test can compose a
    // screen, so a call that compiles but throws on first composition
    // (LifecycleResumeEffect on this Compose UI) shipped to the phone. Robolectric
    // supplies the Android runtime; ui-test drives the composition.
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)

    // Testing
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
    androidTestImplementation(libs.test.runner)
    androidTestImplementation(libs.test.rules)
    androidTestImplementation(libs.test.ext.junit)
    androidTestImplementation(libs.hilt.android.testing)
    kspAndroidTest(libs.hilt.compiler)
}
