import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Base64
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// vcpkg supplies libsodium. VCPKG_ROOT must point at a checkout of the registry
// at the baseline commit named in vcpkg.json at the repository root.
val vcpkgRoot: String = System.getenv("VCPKG_ROOT")
    ?: throw GradleException("Set VCPKG_ROOT to the vcpkg checkout (see README.md).")

// Account configuration (Stage 5A): the Supabase project URL, its public key,
// and the Google Web client ID, read from android/secrets.properties, which git
// ignores. secrets.properties.example lists the names. Missing file or missing
// names give empty strings and the account features report "not configured".
val secrets = Properties().also { p ->
    val f = rootProject.file("secrets.properties")
    if (f.isFile) f.inputStream().use { p.load(it) }
}
fun secret(name: String): String = "\"" + (secrets.getProperty(name) ?: "").trim().replace("\"", "") + "\""

android {
    namespace = "com.privatevault.app"
    compileSdk = 36
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.privatevault.app"
        minSdk = 28
        targetSdk = 35
        versionCode = 11
        versionName = "0.11.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "SUPABASE_URL", secret("SUPABASE_URL"))
        buildConfigField("String", "SUPABASE_ANON_KEY", secret("SUPABASE_ANON_KEY"))
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", secret("GOOGLE_WEB_CLIENT_ID"))
        // Firebase Cloud Messaging without the Google services plugin (Stage
        // 5B, D-066): the four values of the Firebase Android app.
        buildConfigField("String", "FIREBASE_PROJECT_ID", secret("FIREBASE_PROJECT_ID"))
        buildConfigField("String", "FIREBASE_APP_ID", secret("FIREBASE_APP_ID"))
        buildConfigField("String", "FIREBASE_API_KEY", secret("FIREBASE_API_KEY"))
        buildConfigField("String", "FIREBASE_SENDER_ID", secret("FIREBASE_SENDER_ID"))
        // The two email test users for the instrumented tests against the
        // project (D-058) travel as instrumentation arguments, base64 so the
        // shell passes any character; they are never in an APK.
        for (name in listOf("TEST_USER_A", "TEST_PASSWORD_A", "TEST_USER_B", "TEST_PASSWORD_B", "TEST_USER_C", "TEST_PASSWORD_C")) {
            val value = (secrets.getProperty(name) ?: "").trim()
            testInstrumentationRunnerArguments[name + "_B64"] = Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))
        }

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }

        externalNativeBuild {
            cmake {
                // This toolchain argument overrides the one AGP adds. The root
                // CMakeLists.txt chainloads the NDK toolchain through vcpkg.
                arguments += listOf(
                    "-DCMAKE_TOOLCHAIN_FILE=${vcpkgRoot.replace('\\', '/')}/scripts/buildsystems/vcpkg.cmake",
                    "-DANDROID_STL=c++_static",
                    "-DVCPKG_INSTALL_OPTIONS=--clean-after-build"
                )
            }
        }
    }

    buildTypes {
        debug {
            // Test hooks (slow source, fault injection, plaintext readback for
            // tests) exist only in this variant's native library.
            externalNativeBuild {
                cmake {
                    arguments += "-DPV_ANDROID_DEBUG_HOOKS=ON"
                }
            }
        }
        release {
            isMinifyEnabled = false
        }
        // Non-debuggable build with optimized native code for the Phase 2
        // performance measurements. Signed with the debug key so it installs
        // on test devices; run-as does not work on it, results come from logcat.
        create("benchmark") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            matchingFallbacks += listOf("release")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("../../CMakeLists.txt")
            version = "4.1.2"
        }
    }

    // Golden vectors and the EXIF orientation fixtures are packaged as assets
    // of the instrumented test APK only. Both directories carry a README,
    // which the asset merge would report as a duplicate, so READMEs are not
    // packaged (the default ignore pattern plus README.md).
    sourceSets {
        getByName("androidTest") {
            assets.srcDirs("../../tests/fixtures/v1", "../../tests/fixtures/exif")
        }
    }
    androidResources {
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:<dir>_*:!CVS:!thumbs.db:!picasa.ini:!*~:!README.md"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    lint {
        // Use of a @RestrictTo API in app code fails the build.
        error += "RestrictedApi"
        abortOnError = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // CameraX (Phase 2). Versions pinned; metadata in docs/DEPENDENCIES.md.
    implementation("androidx.camera:camera-core:1.6.2")
    implementation("androidx.camera:camera-camera2:1.6.2")
    implementation("androidx.camera:camera-lifecycle:1.6.2")
    // camera-view declares camera-video, which brings media3 1.9.0 and guava
    // into every variant. The app uses PreviewView only, so camera-video is
    // kept out (docs/PHASE3B_DESIGN.md, P3-10).
    implementation("androidx.camera:camera-view:1.6.2") {
        exclude(group = "androidx.camera", module = "camera-video")
    }
    // ComponentActivity is the LifecycleOwner CameraX binds to.
    implementation("androidx.activity:activity:1.10.1")
    // ExoPlayer for the video viewer (docs/PHASE3D_DESIGN.md Section 3). It
    // brings media3-extractor, -decoder, -datasource, -database, -container,
    // and -common; its WAKE_LOCK permission is removed in the manifest.
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    // Video prototype, debug variant only: the muxer for the recording and
    // the extractor declared for the key-frame investigation.
    debugImplementation("androidx.media3:media3-muxer:1.11.1")
    debugImplementation("androidx.media3:media3-extractor:1.11.1")

    // Google sign-in through Credential Manager (Phase 5A, D-052). The
    // Supabase calls use the platform HttpsURLConnection; no network library.
    // googleid 1.2.1 is compiled with Kotlin 2.4, hence the Kotlin plugin
    // version in settings.gradle.kts. Its biometric permissions and the
    // exported revocation service are removed in the manifest (D-057).
    implementation("androidx.credentials:credentials:1.6.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.6.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.2.1")

    // Phase 5B (docs/PHASE5B_DESIGN.md): the WebRTC data channel, the WebSocket
    // client for Realtime signaling, and Firebase Cloud Messaging for the wake
    // message. No other Firebase product.
    implementation("io.getstream:stream-webrtc-android:1.3.10")
    implementation("com.squareup.okhttp3:okhttp:5.4.0")
    implementation("com.google.firebase:firebase-messaging:26.0.3")

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("junit:junit:4.13.2")
}
