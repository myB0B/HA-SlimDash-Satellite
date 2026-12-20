import java.util.Properties

plugins {
    id("com.android.application")
}

// Key of the published versions: a file outside the project, named by signing.properties in local.properties
// (storeFile, storePassword, keyAlias, keyPassword). Without it, the release APK is not signed.
fun properties(file: File) = Properties().apply { if (file.exists()) file.inputStream().use { load(it) } }
val signing = properties(rootProject.file("local.properties")).getProperty("signing.properties")?.let { properties(file(it)) }

android {
    namespace = "com.slimdash.satellite"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.slimdash.satellite"
        minSdk = 19
        targetSdk = 36
        versionCode = 64
        versionName = "0.6.1-dev4"
        multiDexEnabled = true
        // Where the app looks for its new versions (-PupdateRepo=owner/name to change it).
        resValue("string", "update_repo", project.findProperty("updateRepo") as String? ?: "myB0B/HA-SlimDash-Satellite")
    }

    buildFeatures { resValues = true }

    signingConfigs {
        if (signing != null) create("release") {
            storeFile = file(signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("keyPassword")
        }
    }

    buildTypes {
        debug {
            // The same key as the published versions: one can replace the other on a device.
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
        release {
            isMinifyEnabled = true
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
        // Java 8+ library calls (e.g. Map.getOrDefault in JmDNS) are rewritten for Android 4.4.
        isCoreLibraryDesugaringEnabled = true
    }

    packaging {
        resources.excludes += setOf("META-INF/versions/**", "META-INF/*.kotlin_module", "META-INF/LICENSE*")
    }
}

dependencies {
    implementation(project(":esphome-api"))
    // HTTPS to GitHub on Android 4.4, whose own ciphers GitHub no longer accepts.
    implementation("org.bouncycastle:bctls-jdk18on:1.87")
    implementation("org.jmdns:jmdns:3.6.5")
    // QR code of the ESPHome key. 3.3.x: the last line built for Java 7 (Android 4.4).
    implementation("com.google.zxing:core:3.3.3")
    implementation("androidx.multidex:multidex:2.0.1")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}
