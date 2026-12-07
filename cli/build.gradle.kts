plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

// cli/ — a thin wrapper over the local API. Must not depend on core, daemon or plugins (checkModuleBoundaries).
dependencies {
    runtimeOnly(libs.slf4j.nop) // Ktor logs through SLF4J; our own logger reports what matters
    implementation(project(":api-client"))

    testImplementation(kotlin("test"))
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    // Tests run a real daemon to drive the CLI against; test configurations are exempt from the UI boundary rule.
    testImplementation(project(":daemon"))
    testImplementation(testFixtures(project(":core")))
}

application {
    mainClass.set("dev.connect.cli.MainKt")
    applicationName = "connect"
    // Lets `connect daemon start` find `connectd` next to itself in an installed distribution.
    applicationDefaultJvmArgs = listOf("-Dconnect.appHome=__APP_HOME__")
}

tasks.named<CreateStartScripts>("startScripts") {
    doLast {
        unixScript.writeText(unixScript.readText().replace("__APP_HOME__", "'\"\$APP_HOME\"'"))
        windowsScript.writeText(windowsScript.readText().replace("__APP_HOME__", "%APP_HOME%"))
    }
}
