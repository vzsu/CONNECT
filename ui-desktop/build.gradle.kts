plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.mp)
    alias(libs.plugins.kotlin.compose)
}

// ui-desktop — the Island (island-window.md). Talks to the daemon over the local API only (api-client); every pixel
// and every motion comes from ui-tokens.
dependencies {
    implementation(project(":ui-tokens"))
    implementation(project(":api-client"))
    implementation(compose.desktop.currentOs)
    implementation(libs.coroutines.swing)
    runtimeOnly(libs.slf4j.nop)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit)
}

compose.desktop {
    application {
        mainClass = "dev.connect.ui.desktop.MainKt"
    }
}
