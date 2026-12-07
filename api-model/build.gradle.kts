plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

// The wire contract of the local API. Shared by the daemon (server), api-client, the CLI and both UIs.
// Deliberately depends on nothing of ours: the UI may use this module without reaching into core.
dependencies {
    api(libs.serialization.json)
}
