plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

// `core` is a plain kotlin("jvm") module: it physically cannot import android.* (overview.md).
dependencies {
    api(project(":third-party:noise-kotlin"))
    api(libs.coroutines.core)
    api(libs.serialization.cbor)
    api(libs.serialization.json)
    api(libs.sqldelight.runtime)
    implementation(libs.bouncycastle)
    implementation("org.tomlj:tomlj:1.1.1")

    testImplementation(kotlin("test"))
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.sqldelight.jvm.driver)
}
