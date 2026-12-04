plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.motionkey"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.motionkey"
        minSdk = 31
        targetSdk = 35
        versionCode = 1
        versionName = "0.2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            // The Pixel (arm64-v8a) is the target; x86_64 is kept so the app also
            // installs on an emulator. MediaPipe's native libs are large, so
            // dropping the two legacy 32-bit ABIs roughly halves the APK.
            abiFilters += listOf("arm64-v8a", "x86_64")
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
    buildFeatures {
        compose = true
    }
    androidResources {
        // .tflite and .task must not be compressed or the runtimes cannot mmap them
        noCompress += listOf("tflite", "task")
    }
    testOptions {
        unitTests {
            // android.util.Log is the only Android API the JVM-tested classes touch
            // (BuildPipeline logs each stage). Returning defaults instead of throwing
            // lets the build pipeline's stages and failures be tested off-device;
            // org.json still resolves to the real android-json dependency below.
            isReturnDefaultValues = true
        }
    }
}

// MediaPipe's Hand Landmarker bundle (~7.5 MB) is fetched at build time instead of
// being committed, so a clone stays small and `./gradlew assembleDebug` still needs
// no manual setup step.
val handLandmarkerUrl =
    "https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/" +
        "float16/1/hand_landmarker.task"
val handLandmarkerAsset = file("src/main/assets/hand_landmarker.task")

val fetchHandLandmarkerModel by tasks.registering {
    description = "Downloads the MediaPipe Hand Landmarker task bundle into assets."
    outputs.file(handLandmarkerAsset)
    onlyIf { !handLandmarkerAsset.exists() }
    doLast {
        logger.lifecycle("Fetching Hand Landmarker model (~7.5 MB) from $handLandmarkerUrl")
        handLandmarkerAsset.parentFile.mkdirs()
        val tmp = File("${handLandmarkerAsset.path}.part")
        try {
            uri(handLandmarkerUrl).toURL().openStream().use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            }
            // A captive portal or proxy returns a small HTML page with HTTP 200;
            // baking that into assets fails much later with a confusing
            // MediaPipe error, so reject it here.
            check(tmp.length() > 1_000_000) {
                "downloaded only ${tmp.length()} bytes — this is not the model " +
                    "(a proxy or captive portal probably intercepted the request)"
            }
            tmp.renameTo(handLandmarkerAsset)
        } catch (e: Exception) {
            tmp.delete()
            throw GradleException(
                "Could not download the MediaPipe Hand Landmarker model.\n" +
                    "  Check your network, then re-run the build. To install it by hand:\n" +
                    "    curl -L -o ${handLandmarkerAsset.path} \\\n      $handLandmarkerUrl",
                e,
            )
        }
    }
}

tasks.named("preBuild") { dependsOn(fetchHandLandmarkerModel) }

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // CameraX: preview + frame analysis + video recording. camera-video is what
    // makes "Start or stop recording" produce a real mp4 rather than a counter.
    implementation("androidx.camera:camera-core:1.3.4")
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("androidx.camera:camera-view:1.3.4")
    implementation("androidx.camera:camera-video:1.3.4")

    // MediaPipe Hand Landmarker — 21 landmarks per hand, on-device
    implementation("com.google.mediapipe:tasks-vision:0.10.14")

    // LiteRT with XNNPACK — picks up Arm-optimized (KleidiAI) kernels on Pixel CPUs
    implementation("com.google.ai.edge.litert:litert:1.0.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    // Virtual time, so the guided capture session's countdowns and clip durations
    // are driven deterministically instead of by sleeping through them.
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    // Real org.json on the unit-test classpath — the android.jar stub throws on
    // every call, and model metadata parsing is worth testing without a device.
    // Apache-2.0 repackaging of android-json (the JSON.org licence is avoided).
    testImplementation("com.vaadin.external.google:android-json:0.0.20131108.vaadin1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.1")
}
