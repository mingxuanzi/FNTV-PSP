import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "com.qiaokes.fntv.spatial"
    compileSdk = 35
    ndkVersion = "27.0.12077973"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    defaultConfig {
        applicationId = "com.qiaokes.fntv.spatial"
        minSdk = 35
        targetSdk = 35
        versionCode = 14
        versionName = "V1.2.6"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters.add("arm64-v8a") }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildFeatures {
        compose = true
    }
    androidResources {
        // Keep Depth Anything 3 ONNX models and 3D cinema environment GLB/HDR assets uncompressed.
        noCompress += listOf("onnx", "data", "glb", "hdr", "ktx")
    }
    packaging {
        jniLibs {
            // Required so Qualcomm QNN HTP V81 DSP skel .so libraries exist in nativeLibraryDir for FastRPC.
            useLegacyPackaging = true
            // Trim pre-2022 legacy phone DSP skels while retaining all modern Snapdragon XR/8-series HTP (V73..V85).
            excludes += setOf(
                "lib/arm64-v8a/libQnnDsp.so",
                "lib/arm64-v8a/libQnnDspV66Skel.so",
                "lib/arm64-v8a/libQnnDspV66Stub.so",
                "lib/arm64-v8a/libQnnHtpV68Skel.so",
                "lib/arm64-v8a/libQnnHtpV68Stub.so",
                "lib/arm64-v8a/libQnnHtpV69Skel.so",
                "lib/arm64-v8a/libQnnHtpV69Stub.so",
            )
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(platform(libs.spatial.bom))
    implementation(libs.spatial.core)
    implementation(libs.spatial.ui.platform)
    implementation(libs.spatial.ui.foundation)
    implementation(libs.spatial.ui.design)
    implementation(libs.spatial.ui.sense)
    implementation(libs.spatial.ui.tracking)
    implementation(libs.androidx.ui.tooling)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.appcompat)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.security:security-crypto:1.1.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // On-device AI depth estimation (Qualcomm AI Hub Depth-Anything-V3 da3-small FP16 ~25ms on SM8850P Hexagon HTP V81)
    implementation("com.microsoft.onnxruntime:onnxruntime-android-qnn:1.29.0")
    implementation("com.qualcomm.qti:qnn-runtime:2.52.0")
    // Media3 ExoPlayer surface-output bridge for unified 4K HDR / 2D-to-3D / GPU SR playback
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.8.0")
    // In-process FFmpeg audio + software VP9/VP8 video decoder (libvpx-vp9 + E-AC-3/DTS/TrueHD/AC-3)
    implementation("io.github.anilbeesetti:nextlib-media3ext:1.8.0-0.9.0")
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    debugImplementation(libs.androidx.ui.tooling.preview)
}

configurations.all {
    resolutionStrategy {
        exclude("androidx.compose.ui", "ui")
        exclude("androidx.compose.ui", "ui-graphics")
        exclude("androidx.compose.ui", "ui-text")
        exclude("androidx.compose.foundation", "foundation")
    }
}

abstract class AssembleDepthModelWeightsTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val partsDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun assemble() {
        val parts = partsDir.get().asFile
            .listFiles { file -> file.isFile && file.name.startsWith("depth_anything_v3.data.part") }
            ?.sortedBy { it.name.substringAfter(".part").toInt() }
            ?: error("Missing depth_anything_v3.data.part* files")
        require(parts.isNotEmpty()) { "No depth_anything_v3.data.part* files found" }
        val target = outputDir.get().file("models/depth_anything_v3/depth_anything_v3.data").asFile
        target.parentFile.mkdirs()
        target.outputStream().buffered(1024 * 1024).use { out ->
            parts.forEach { part ->
                part.inputStream().buffered(1024 * 1024).use { inp ->
                    inp.copyTo(out)
                }
            }
        }
    }
}

androidComponents {
    onVariants { variant ->
        val taskName = "assemble${variant.name.replaceFirstChar { it.uppercase() }}DepthModelWeights"
        val assembleTask = tasks.register<AssembleDepthModelWeightsTask>(taskName) {
            partsDir.set(layout.projectDirectory.dir("src/main/model-parts/depth_anything_v3"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(
            assembleTask,
            AssembleDepthModelWeightsTask::outputDir,
        )
    }
}
