plugins { id("com.android.application") version "9.2.1" }

// ESRGAN x4, the model TensorFlow's super_resolution example app downloads.
val model = file("src/main/assets/esrgan.tflite")
if (!model.exists()) {
    model.parentFile.mkdirs()
    uri("https://storage.googleapis.com/download.tensorflow.org/models/tflite/esrgan/ESRGAN.tflite").toURL()
        .openStream().use { i -> model.outputStream().use { i.copyTo(it) } }
}

android {
    namespace = "dev.glasscam"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.glasscam"
        minSdk = 29
        targetSdk = 36
        versionCode = 2
        versionName = "0.2.0"
        ndk { abiFilters += "arm64-v8a" }
    }
    val ks = System.getenv("KEYSTORE_FILE")
    signingConfigs {
        if (ks != null) create("own") {
            storeFile = file(ks)
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = "glasscam"
            keyPassword = System.getenv("KEYSTORE_PASSWORD")
        }
    }
    buildTypes {
        release { signingConfig = signingConfigs.getByName(if (ks != null) "own" else "debug") }
    }
    sourceSets["main"].java.directories.add("../rust-glass/crates/rust-glass/android/java")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("com.google.ai.edge.litert:litert:1.4.0")
    implementation("androidx.games:games-activity:4.4.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.core:core:1.16.0")
}
