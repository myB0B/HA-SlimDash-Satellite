import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_1_8) }
}

dependencies {
    // Only the lightweight primitives are used (X25519, ChaCha20-Poly1305, SHA-256, HMAC):
    // they are missing from old Android versions.
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    testImplementation(kotlin("test"))
}

// Demo server for testing on a PC with the aioesphomeapi Python client.
tasks.register<JavaExec>("runDemo") {
    group = "verification"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.slimdash.satellite.esphome.DemoServerKt")
    args = (project.findProperty("demoArgs") as String? ?: "").split(" ").filter { it.isNotBlank() }
}
