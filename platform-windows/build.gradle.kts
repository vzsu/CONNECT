plugins {
    alias(libs.plugins.kotlin.jvm)
}

// JVM-on-Windows implementations of core interfaces (overview.md): DPAPI key store, SendInput/hooks via JNA.
// Every class here must be safe to *load* on any OS and only touch Win32 when actually running on Windows.
dependencies {
    implementation(project(":core"))
    implementation(libs.jna)
    implementation(libs.jna.platform)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit)
}
