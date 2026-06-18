import org.gradle.api.GradleException

import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Bundle Vosk Mandarin small model into APK assets (one-time fetch during Gradle build, not on the phone).
private val voskModelDownloadUri =
    URI.create("https://alphacephei.com/vosk/models/vosk-model-small-cn-0.22.zip")

tasks.register("prepareVoskModel") {
    group = "vosk"
    description = "Downloads Vosk small Chinese (Mandarin) model into src/main/assets (needs network once)."
    val marker = File(projectDir, "src/main/assets/vosk-model-small-cn-0.22/am/final.mdl")
    val zip = File(buildDir, "intermediates/vosk-fetch/vosk-model-small-cn-0.22.zip")
    val assetsOut = File(projectDir, "src/main/assets")
    onlyIf { !marker.exists() }
    doLast {
        File(assetsOut, "vosk-model-small-en-us-0.15").deleteRecursively()
        zip.parentFile?.mkdirs()
        if (zip.exists()) {
            zip.delete()
        }
        val conn = voskModelDownloadUri.toURL().openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 30_000
        conn.readTimeout = 600_000
        conn.setRequestProperty("User-Agent", "RubyCam-Gradle")
        conn.connect()
        if (conn.responseCode !in 200..299) {
            conn.disconnect()
            throw GradleException("Vosk model download failed: HTTP ${conn.responseCode}")
        }
        conn.inputStream.use { input ->
            zip.outputStream().use { output -> input.copyTo(output) }
        }
        conn.disconnect()

        copy {
            from(zipTree(zip))
            into(assetsOut)
        }
    }
}

tasks.named("preBuild").configure { dependsOn("prepareVoskModel") }

android {
    namespace = "com.example.rubycam"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.rubycam"
        minSdk = 26
        targetSdk = 35
        versionCode = 94
        versionName = "7.4.3"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            val propsFile = rootProject.file("keystore.properties")
            if (propsFile.isFile) {
                val props = Properties()
                propsFile.inputStream().use { props.load(it) }
                storeFile = rootProject.file(props.getProperty("storeFile")!!)
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("release")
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
        viewBinding = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    androidResources {
        noCompress += listOf("mdl", "fst", "ie", "mat", "dubm", "int", "stats")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    // Apache-2.0 offline ASR — no account or API key (https://alphacephei.com/vosk/)
    implementation("com.alphacephei:vosk-android:0.3.75")

    // Offline person detection (pose model bundled via AndroidManifest meta-data).
    implementation("com.google.mlkit:pose-detection:18.0.0-beta5")

    // LAN HTTPS remote transfer (self-signed cert + mDNS hostname).
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.78.1")
    implementation("org.jmdns:jmdns:3.5.9")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation("androidx.test:core:1.6.1")
}

configurations.matching { it.name.endsWith("RuntimeClasspathCopy") }.configureEach {
    isCanBeConsumed = false
}
