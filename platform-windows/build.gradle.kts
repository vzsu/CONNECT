plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

// JVM-on-Windows implementations of core and plugin interfaces (overview.md): DPAPI key store, the SMTC media source,
// SendInput/hooks via JNA. Every class here must be safe to *load* on any OS and only touch Windows when actually
// running on Windows.
dependencies {
    implementation(project(":core"))
    implementation(project(":plugins:media"))
    implementation(libs.jna)
    implementation(libs.jna.platform)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}
