plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.jvm") version "2.5.0" apply false
}

// Optional: build outside the project folder (e.g. when it is in a synced folder such as Nextcloud,
// whose client can turn build files into placeholders). Set build.root in local.properties.
val buildRoot = rootDir.resolve("local.properties").takeIf { it.exists() }
    ?.readLines()?.firstOrNull { it.startsWith("build.root=") }?.substringAfter("=")?.trim()
if (!buildRoot.isNullOrEmpty()) {
    allprojects {
        layout.buildDirectory.set(file("$buildRoot/${rootProject.name}/${project.name}"))
    }
}
