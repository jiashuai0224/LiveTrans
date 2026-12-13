import java.io.File
import java.net.URL

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "io.github.livetrans.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.github.livetrans.app"
        minSdk = 29
        targetSdk = 35
        // Keep local builds installable; CI builds get a monotonically increasing code.
        val ciRunNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0
        versionCode = 39 + ciRunNumber
        versionName = "2.1.$ciRunNumber"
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
