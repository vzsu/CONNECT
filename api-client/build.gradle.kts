plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

// Thin Ktor client over the local API. Used by the CLI, the Island and the Android UI — the only door into the daemon.
dependencies {
    api(project(":api-model"))
    api(libs.coroutines.core)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.websockets)
}
