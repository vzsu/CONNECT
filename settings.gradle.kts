import java.util.Properties

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "connect"

// --- Android SDK detection -------------------------------------------------
// `./gradlew build` must work from a clean clone with only a JDK installed
// (08-dev-process). Android modules are included only when an SDK is present.
val localProps = Properties().apply {
    val f = file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val sdkDir = localProps.getProperty("sdk.dir")
    ?: System.getenv("ANDROID_HOME")
    ?: System.getenv("ANDROID_SDK_ROOT")
val androidEnabled = sdkDir != null && file(sdkDir).exists() &&
    (providers.gradleProperty("connect.android").orNull ?: "true") != "false"
gradle.extensions.extraProperties["connect.androidEnabled"] = androidEnabled
if (!androidEnabled) {
    logger.warn("CONNECT: no Android SDK found — building JVM modules only.")
}

// --- Modules (02-architecture/overview.md module map) -----------------------
include(":third-party:noise-kotlin")
include(":core")
include(":api-model")
include(":api-client")
include(":plugins:ping")
include(":plugins:files")
include(":plugins:clipboard")
include(":plugins:input")
include(":plugins:fleet")
include(":plugins:media")
include(":daemon")
include(":platform-windows")
include(":ui-tokens")
include(":ui-desktop")
include(":cli")
include(":tools:bench")

if (androidEnabled) {
    include(":platform-android")
    include(":ui-android")
    include(":android-app")
}
