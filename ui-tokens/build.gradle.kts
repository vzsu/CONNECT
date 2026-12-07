plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.compose.mp)
    alias(libs.plugins.kotlin.compose)
}

// ui-tokens — design tokens, the three springs and the shared component set (visual-language-and-tokens.md).
// Compose Multiplatform so the Island (desktop) and the Android app use the very same components.
val androidEnabled = rootProject.extra.properties["connect.androidEnabled"] as? Boolean
    ?: (gradle.extensions.extraProperties["connect.androidEnabled"] as Boolean)
if (androidEnabled) apply(plugin = "com.android.library")

kotlin {
    jvm("desktop")
    if (androidEnabled) androidTarget()

    sourceSets {
        commonMain.dependencies {
            api(compose.runtime)
            api(compose.foundation)
            api(compose.ui)
            api(compose.animation)
            api(compose.components.resources)
        }
        val desktopTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.junit)
                // Skia natives so the gallery can be rendered headlessly to PNG (GalleryRenderTest).
                implementation(compose.desktop.currentOs)
            }
        }
    }
}

compose.resources {
    publicResClass = true
    packageOfResClass = "dev.connect.ui.tokens.res"
    generateResClass = always
}

if (androidEnabled) {
    extensions.configure<com.android.build.gradle.LibraryExtension>("android") {
        namespace = "dev.connect.ui.tokens"
        compileSdk = 36
        defaultConfig { minSdk = 26 }
        compileOptions {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
        }
    }
}
