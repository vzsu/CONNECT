plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

// platform-android — everything Android-specific under the daemon: the one foreground service, NsdManager discovery
// with the MulticastLock, the Keystore-wrapped secret store, SAF storage, the SQLite driver, the fleet probe, the
// OEM battery guide (05-platform-android/*). The daemon itself is the very same class the desktop runs.
android {
    namespace = "dev.connect.platform.android"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    api(project(":daemon")) {
        // Desktop-only pieces of the daemon module: jmdns (NsdManager replaces it), the JDBC SQLite driver
        // (AndroidSqliteDriver replaces it), the Windows DPAPI store and its JNA.
        exclude(group = "org.jmdns")
        exclude(group = "app.cash.sqldelight", module = "sqlite-driver")
        exclude(group = "app.cash.sqldelight", module = "jdbc-driver")
        exclude(group = "org.xerial")
        exclude(group = "dev.connect", module = "platform-windows")
        exclude(group = "net.java.dev.jna")
    }
    api(libs.coroutines.android)
    implementation(libs.sqldelight.android.driver)
    implementation(libs.core.ktx)
    implementation(libs.work.runtime)
    implementation(libs.documentfile)
    api(libs.lifecycle.service) // ConnectService extends LifecycleService: part of this module's API

    testImplementation(kotlin("test"))
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}
