plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

// daemon/ — the headless runner: core + plugins + local API (Ktor). The same Daemon class runs inside the Android
// foreground service; the desktop-only pieces (jmdns, JDBC SQLite, file secret store) are excluded there.
dependencies {
    runtimeOnly(libs.slf4j.nop) // Ktor logs through SLF4J; our own logger reports what matters
    api(project(":core"))
    api(project(":api-model"))
    api(project(":plugins:files"))
    api(project(":plugins:ping"))
    api(project(":plugins:fleet"))
    api(project(":plugins:input"))
    api(project(":plugins:media"))

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.websockets)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.json)

    // Desktop only (excluded by :android-app).
    implementation(libs.jmdns)
    implementation(libs.sqldelight.jvm.driver)
    // Platform secret stores are discovered at runtime (SecretStoreProvider); never a compile-time dependency.
    runtimeOnly(project(":platform-windows"))

    testImplementation(kotlin("test"))
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.ktor.client.cio)
    testImplementation(libs.ktor.client.websockets)
    testImplementation(testFixtures(project(":core")))
    testImplementation(project(":api-client"))
}

application {
    mainClass.set("dev.connect.daemon.MainKt")
    applicationName = "connectd"
    // daemon-and-shell.md: ZGC from the first commit — sub-millisecond pauses; switching collectors later
    // invalidates every latency measurement taken before.
    applicationDefaultJvmArgs = listOf("-XX:+UseZGC", "-Xmx512m", "-XX:MaxDirectMemorySize=128m", "-Djava.net.preferIPv4Stack=false")
}

tasks.test {
    maxHeapSize = "1g"
}
