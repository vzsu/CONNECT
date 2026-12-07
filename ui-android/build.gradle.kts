plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// ui-android — the Android screens. Talks to the daemon ONLY through the local API over loopback, even though the
// daemon runs in the same process (kotlin-setup-and-storage.md): no :core, :daemon, plugin or platform module here
// (checkModuleBoundaries enforces it). Every visual comes from :ui-tokens.
android {
    namespace = "dev.connect.ui.android"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    testOptions {
        unitTests.isReturnDefaultValues = true
        // ScreenRenderTest draws the real screens with Robolectric's native graphics and saves PNGs.
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    api(project(":ui-tokens"))
    api(project(":api-client"))
    api(project(":api-model"))
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.coroutines.android)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    debugImplementation(platform(libs.compose.bom))
    debugImplementation(libs.compose.ui.test.manifest) // hosts createComposeRule's activity in unit tests
}
