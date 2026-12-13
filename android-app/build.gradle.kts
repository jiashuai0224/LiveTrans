import java.io.File
import java.net.URL
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "io.github.livetrans.app"
    compileSdk = 35
    // Build the device-test APK against the same signed Release app that will be installed.
    testBuildType = "release"
    flavorDimensions += "edition"
    productFlavors {
        create("gtcrnTest") {
            dimension = "edition"
            applicationIdSuffix = ".gtcrntest"
            versionNameSuffix = "-gtcrn-test"
        }
    }
    defaultConfig {
        applicationId = "io.github.livetrans.app"
        minSdk = 29
        targetSdk = 35
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // This experimental workflow has its own run counter. Keep its APK newer than
        // the current mainline 2.1.73 installation (versionCode 112), while allowing
        // subsequent mainline builds to continue their normal monotonically increasing codes.
        val ciRunNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0
        versionCode = 111 + ciRunNumber
        versionName = "2.1.${ciRunNumber + 72}"
    }
    signingConfigs {
        create("release") {
            val storePath = System.getenv("LIVETRANS_KEYSTORE_PATH")
            if (!storePath.isNullOrBlank()) {
                storeFile = file(storePath)
                storePassword = System.getenv("LIVETRANS_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("LIVETRANS_KEY_ALIAS")
                keyPassword = System.getenv("LIVETRANS_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation(project(":domain"))
    implementation(project(":engine-gemini"))
    implementation(project(":subtitle-coordinator"))
    implementation(project(":media-session"))
    implementation(project(":storage-android"))
    implementation(project(":audio-capture-android"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.10.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.23.1")
    compileOnly("de.robv.android.xposed:api:82")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}


// Pin the official Silero 16 kHz ONNX model revision. The model is bundled as an app asset;
// downloading is a build-time operation, never a runtime network dependency.
val sileroAssetsDir = layout.buildDirectory.dir("generated/silero-vad-assets")
val sileroModelAsset = sileroAssetsDir.map { it.file("silero_vad_16k_op15.onnx") }
val downloadSileroVadModel by tasks.registering {
    outputs.file(sileroModelAsset)
    doLast {
        val target = sileroModelAsset.get().asFile
        if (!target.exists() || target.length() != 1_250_932L) {
            target.parentFile.mkdirs()
            val temporary = File(target.parentFile, target.name + ".download")
            val url = URL(
                "https://raw.githubusercontent.com/snakers4/silero-vad/446da2ad95fc90d67a3b12e12ea3f5410b9b3ec4/src/silero_vad/data/silero_vad_16k_op15.onnx"
            )
            val connection = url.openConnection()
            connection.setConnectTimeout(20_000)
            connection.setReadTimeout(60_000)
            connection.setRequestProperty("User-Agent", "LiveTrans-Android-Build")
            connection.getInputStream().use { input ->
                temporary.outputStream().use { output -> input.copyTo(output) }
            }
            check(temporary.length() == 1_250_932L) {
                "Silero VAD model download has unexpected size: ${temporary.length()}"
            }
            check(temporary.renameTo(target)) { "Unable to move downloaded Silero VAD model into assets" }
        }
    }
}
android.sourceSets.getByName("main").assets.srcDir(sileroAssetsDir)
tasks.named("preBuild").configure {
    dependsOn(downloadSileroVadModel)
}

// GTCRN is an instrumentation-only candidate. Its model is placed exclusively in androidTest
// assets and is never added to the production APK. Pin both upstream revision and SHA-256.
val gtcrnAndroidTestAssetsDir = layout.buildDirectory.dir("generated/gtcrn-android-test-assets")
val gtcrnModelAsset = gtcrnAndroidTestAssetsDir.map { it.file("gtcrn.onnx") }
val downloadGtcrnAndroidTestModel by tasks.registering {
    outputs.file(gtcrnModelAsset)
    doLast {
        val target = gtcrnModelAsset.get().asFile
        val expectedSha256 = "f648b02f2d7ff96ebcb0eec2219688a08ed12fe7e3d50f248605a90eba8cad17"
        fun sha256(file: File): String = MessageDigest.getInstance("SHA-256")
            .digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        if (!target.exists() || sha256(target) != expectedSha256) {
            target.parentFile.mkdirs()
            val temporary = File(target.parentFile, target.name + ".download")
            val url = URL(
                "https://raw.githubusercontent.com/Xiaobin-Rong/gtcrn/3862c44808dca492ea5a8a145d2dc2a1028d08c8/stream/onnx_models/gtcrn.onnx"
            )
            val connection = url.openConnection()
            connection.setConnectTimeout(20_000)
            connection.setReadTimeout(60_000)
            connection.setRequestProperty("User-Agent", "LiveTrans-GTCRN-Evaluation")
            connection.getInputStream().use { input ->
                temporary.outputStream().use { output -> input.copyTo(output) }
            }
            check(temporary.length() == 352_084L) {
                "GTCRN model download has unexpected size: ${temporary.length()}"
            }
            check(sha256(temporary) == expectedSha256) {
                "GTCRN model SHA-256 verification failed"
            }
            check(temporary.renameTo(target)) { "Unable to move GTCRN model into androidTest assets" }
        }
    }
}
android.sourceSets.getByName("androidTest").assets.srcDir(gtcrnAndroidTestAssetsDir)
tasks.matching { it.name == "preDebugAndroidTestBuild" || it.name == "preReleaseAndroidTestBuild" }.configureEach {
    dependsOn(downloadGtcrnAndroidTestModel)
}


// The standalone GTCRN tester gets its own package ID and its own model asset.
// The production LiveTrans release variant never packages this model.
val gtcrnStandaloneAssetsDir = layout.buildDirectory.dir("generated/gtcrn-standalone-assets")
val gtcrnStandaloneModel = gtcrnStandaloneAssetsDir.map { it.file("gtcrn.onnx") }
val downloadGtcrnStandaloneModel by tasks.registering {
    outputs.file(gtcrnStandaloneModel)
    doLast {
        val target = gtcrnStandaloneModel.get().asFile
        val expectedSha256 = "f648b02f2d7ff96ebcb0eec2219688a08ed12fe7e3d50f248605a90eba8cad17"
        fun sha256(file: File): String = MessageDigest.getInstance("SHA-256")
            .digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        if (!target.exists() || sha256(target) != expectedSha256) {
            target.parentFile.mkdirs()
            val temporary = File(target.parentFile, target.name + ".download")
            val connection = URL("https://raw.githubusercontent.com/Xiaobin-Rong/gtcrn/3862c44808dca492ea5a8a145d2dc2a1028d08c8/stream/onnx_models/gtcrn.onnx").openConnection()
            connection.setConnectTimeout(20_000)
            connection.setReadTimeout(60_000)
            connection.setRequestProperty("User-Agent", "LiveTrans-GTCRN-Standalone")
            connection.getInputStream().use { input -> temporary.outputStream().use { output -> input.copyTo(output) } }
            check(temporary.length() == 352_084L && sha256(temporary) == expectedSha256) { "GTCRN model verification failed" }
            check(temporary.renameTo(target)) { "Unable to move GTCRN model into standalone assets" }
        }
    }
}
android.sourceSets.getByName("gtcrnTest").assets.srcDir(gtcrnStandaloneAssetsDir)
tasks.matching { it.name == "preGtcrnTestReleaseBuild" }.configureEach {
    dependsOn(downloadGtcrnStandaloneModel)
}
