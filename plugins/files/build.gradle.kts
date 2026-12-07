plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

// Plugins depend on :core only (plugin-sdk.md).
dependencies {
    implementation(project(":core"))

    testImplementation(kotlin("test"))
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.sqldelight.jvm.driver)
    testImplementation(testFixtures(project(":core")))
}
