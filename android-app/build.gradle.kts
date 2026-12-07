plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// android-app — the composition root: the launcher activity, the share target and the glue between the system
// (pickers, permissions, battery settings) and the two layers underneath. :ui-android draws, :platform-android runs.
android {
    namespace = "dev.connect.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.connect.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }
    buildTypes {
        release {
            // R8 keep rules for Ktor, kotlinx.serialization and BouncyCastle are not written yet; ship unminified.
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    // Robolectric runs the real ConnectService (and the Android framework under it) on the JVM: see PhoneToPcTest.
    testOptions { unitTests { isIncludeAndroidResources = true } }
    // Lint the whole Android stack from here: platform-android and ui-android have no app context of their own.
    lint {
        checkDependencies = true
        warningsAsErrors = false
        abortOnError = true
    }
    packaging {
        resources {
            excludes += setOf(
                "META-INF/INDEX.LIST",
                "META-INF/DEPENDENCIES",
                "META-INF/io.netty.versions.properties",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
            )
        }
    }
}

dependencies {
    implementation(project(":platform-android"))
    implementation(project(":ui-android"))
    implementation(libs.activity.compose)
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.runtime.compose)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.work.testing)
    // The PC side of the test: the desktop daemon as it ships (JDBC SQLite), plus tempDir/eventually/sqliteIn.
    testImplementation(project(":daemon"))
    testImplementation(testFixtures(project(":core")))
}
