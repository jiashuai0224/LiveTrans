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
    packaging {
        resources {
            excludes += "META-INF/INDEX.LIST"
            excludes += "META-INF/DEPENDENCIES"
        }
    }
}
dependencies {
    implementation(project(":domain"))
    implementation(project(":engine-gemini"))
    implementation(project(":subtitle-coordinator"))
    implementation(project(":media-session"))
    implementation(project(":audio-capture-android"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.10.0")
    implementation("com.google.genai:google-genai-kotlin:2.6.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    compileOnly("de.robv.android.xposed:api:82")
    testImplementation("junit:junit:4.13.2")
}
