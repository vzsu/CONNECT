plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.mp)
    alias(libs.plugins.kotlin.compose)
}

// ui-desktop — the Island (06-platform-windows/island-window.md). Talks to the daemon through api-client only:
// checkModuleBoundaries rejects core, daemon, plugins and platform-* here. Win32 window styles go through JNA directly.
dependencies {
    implementation(project(":ui-tokens"))
    implementation(project(":api-client"))
    implementation(compose.desktop.currentOs)
    implementation(libs.coroutines.swing)
    implementation(libs.jna)
    implementation(libs.jna.platform)
    runtimeOnly(libs.slf4j.nop)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit)
}

compose.desktop {
    application {
        mainClass = "dev.connect.ui.desktop.island.IslandMainKt"
        jvmArgs += listOf("-Xmx160m")
    }
}
