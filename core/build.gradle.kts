plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-test-fixtures`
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

    // Shared test helpers (temp dirs, SQLite factory, test nodes) for core and plugin tests.
    testFixturesApi(libs.sqldelight.jvm.driver)
    testFixturesApi(libs.coroutines.core)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.sqldelight.jvm.driver)
}
