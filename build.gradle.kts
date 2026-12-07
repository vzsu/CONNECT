import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmCompilerOptions

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.compose.mp) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
}

val androidEnabled = gradle.extensions.extraProperties["connect.androidEnabled"] as Boolean

subprojects {
    group = "dev.connect"
    version = "0.1.0"

    // Everything shared with Android targets Java 17 bytecode. The desktop daemon
    // runs on JDK 21 (ZGC generational) — see ADR-003.
    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<JavaPluginExtension> {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
        }
    }
    tasks.withType<KotlinCompilationTask<*>>().configureEach {
        val opts = compilerOptions
        if (opts is KotlinJvmCompilerOptions) opts.jvmTarget.set(JvmTarget.JVM_17)
    }
    plugins.withId("org.jetbrains.kotlin.plugin.serialization") {
        tasks.withType<KotlinCompilationTask<*>>().configureEach {
            compilerOptions.optIn.add("kotlinx.serialization.ExperimentalSerializationApi")
        }
    }
    tasks.withType<Test>().configureEach {
        maxHeapSize = "1g"
        testLogging {
            events("failed", "skipped")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = providers.gradleProperty("connect.showTestOutput").isPresent
        }
    }
}

// ---------------------------------------------------------------------------
// Module boundary check — 02-architecture/overview.md "Dependency rules".
// Enforced in the build, not by discipline.
// ---------------------------------------------------------------------------
val forbiddenForUi = setOf(":core", ":daemon", ":third-party:noise-kotlin")
val uiModules = setOf(":ui-android", ":ui-desktop", ":cli")

fun projectDeps(p: Project): Set<String> =
    p.configurations
        .filter { c ->
            val n = c.name.lowercase()
            !n.contains("test") && (n.endsWith("implementation") || n.endsWith("api") ||
                n == "compileonly" || n.endsWith("compileonly") || n == "runtimeonly")
        }
        .flatMap { c -> c.dependencies.withType<ProjectDependency>().map { it.path } }
        .toSet()

val checkModuleBoundaries by tasks.registering {
    group = "verification"
    description = "Fails if a module violates the dependency rules in 02-architecture/overview.md."
    doLast {
        val violations = mutableListOf<String>()
        rootProject.subprojects.forEach { p ->
            val deps = projectDeps(p)
            // Rule: UI (and CLI) modules talk to the daemon over the local API only.
            if (p.path in uiModules) {
                deps.filter { it in forbiddenForUi || it.startsWith(":plugins:") || it.startsWith(":platform-") }
                    .forEach { violations += "${p.path} must not depend on $it (UI talks to the daemon via the local API only)" }
            }
            // Rule: plugins depend on core only — never on each other.
            if (p.path.startsWith(":plugins:")) {
                deps.filter { it.startsWith(":plugins:") }
                    .forEach { violations += "${p.path} must not depend on another plugin ($it)" }
                deps.filter { it != ":core" && !it.startsWith(":third-party:") }
                    .filterNot { it.startsWith(":plugins:") }
                    .forEach { violations += "${p.path} may depend on :core only, found $it" }
            }
            // Rule: core depends on nothing platform-specific.
            if (p.path == ":core") {
                deps.filterNot { it.startsWith(":third-party:") }
                    .forEach { violations += ":core must not depend on $it" }
                if (p.plugins.hasPlugin("com.android.library") || p.plugins.hasPlugin("com.android.application")) {
                    violations += ":core must be a plain kotlin(\"jvm\") module"
                }
            }
            // Rule: ui-tokens is leaf design code.
            if (p.path == ":ui-tokens" && deps.isNotEmpty()) {
                violations += ":ui-tokens must not depend on other modules, found $deps"
            }
        }
        if (violations.isNotEmpty()) {
            throw GradleException("Module boundary violations:\n  " + violations.joinToString("\n  "))
        }
        logger.lifecycle("checkModuleBoundaries: OK (${rootProject.subprojects.size} modules checked)")
    }
}

// ---------------------------------------------------------------------------
// Design-token lint — 07-design-system/visual-language-and-tokens.md
// "No hardcoded design values outside ui-tokens — verified by a lint rule".
// ---------------------------------------------------------------------------
val checkDesignTokens by tasks.registering {
    group = "verification"
    description = "Rejects hardcoded colours, dimensions, springs and tweens in UI modules."
    val roots = listOf("ui-desktop/src", "ui-android/src").map { file(it) }
    inputs.files(roots.map { fileTree(it) { include("**/*.kt") } })
    doLast {
        val rules = listOf(
            Regex("""\bColor\s*\(\s*0x""") to "hardcoded colour — use ConnectTokens.Color",
            Regex("""\bColor\.(Red|Green|Blue|Yellow|Cyan|Magenta|White|Black|Gray|DarkGray|LightGray)\b""") to "named colour — use ConnectTokens.Color",
            Regex("""(?<![\w.])\d+(\.\d+)?\s*\.\s*(dp|sp|em)\b""") to "hardcoded dimension — use ConnectTokens.Space/Radius/Type",
            Regex("""\bspring\s*\(""") to "ad-hoc spring — use Motion.standard/emphasis/snappy",
            Regex("""\btween\s*\(""") to "tween is not allowed for interface state — use a Motion spring",
            Regex("""\bRoundedCornerShape\s*\(\s*\d""") to "hardcoded radius — use ConnectTokens.Radius",
            Regex("""\b(blur|Brush\.(linear|radial|vertical|horizontal)Gradient)\s*\(""") to "translucency/gradients are not the language",
        )
        val problems = mutableListOf<String>()
        roots.filter { it.exists() }.forEach { root ->
            root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
                f.readLines().forEachIndexed { i, line ->
                    val code = line.substringBefore("//")
                    if (line.contains("design-lint: allow")) return@forEachIndexed
                    rules.forEach { (re, msg) ->
                        if (re.containsMatchIn(code)) problems += "${f.relativeTo(rootDir)}:${i + 1}: $msg\n      $line"
                    }
                }
            }
        }
        if (problems.isNotEmpty()) throw GradleException("Design-token violations:\n" + problems.joinToString("\n"))
        logger.lifecycle("checkDesignTokens: OK")
    }
}

// ---------------------------------------------------------------------------
// Motion discipline — 07-design-system/motion-theory.md "Exactly three spring specs".
// ---------------------------------------------------------------------------
val checkMotion by tasks.registering {
    group = "verification"
    description = "Exactly three spring specs exist; tween appears only in the reduced-motion fallback."
    doLast {
        val src = rootDir.walkTopDown()
            .filter { f ->
                // Relative paths: the checkout itself may live in a directory called CONNECT; only the docs folder
                // (CONNECT/ inside the repo) and build outputs are skipped.
                val rel = f.relativeTo(rootDir).invariantSeparatorsPath
                f.isFile && f.extension == "kt" && !rel.startsWith("CONNECT/") && "/build/" !in "/$rel"
            }
            .toList()
        val springs = src.flatMap { f -> Regex("""\bspring\s*(<[^>(]*>)?\s*\(""").findAll(f.readText()).map { f.relativeTo(rootDir).path }.toList() }
        val tweens = src.flatMap { f -> Regex("""\btween\s*\(""").findAll(f.readText()).map { f.relativeTo(rootDir).path }.toList() }
        val motionFile = "ui-tokens/src/commonMain/kotlin/dev/connect/ui/tokens/Motion.kt"
        if (springs.size != 3 || springs.any { it != motionFile }) {
            throw GradleException("Expected exactly 3 spring specs in $motionFile, found ${springs.size}: $springs")
        }
        if (tweens.any { it != motionFile } || tweens.size > 1) {
            throw GradleException("tween() is only allowed once, for the reduced-motion fallback in $motionFile. Found: $tweens")
        }
        logger.lifecycle("checkMotion: OK (3 springs, ${tweens.size} reduced-motion tween)")
    }
}

tasks.register("verifyArchitecture") {
    group = "verification"
    dependsOn(checkModuleBoundaries, checkDesignTokens, checkMotion)
}

// --- Desktop distribution: bin/connect + bin/connectd sharing one lib/ ------------------------------------------
// `connect daemon start` finds `connectd` next to itself through -Dconnect.appHome.
val installDesktop by tasks.registering(Sync::class) {
    group = "distribution"
    description = "Installs the CLI and the daemon side by side into build/install/connect"
    dependsOn(":cli:installDist", ":daemon:installDist")
    from(project(":cli").layout.buildDirectory.dir("install/connect"))
    from(project(":daemon").layout.buildDirectory.dir("install/connectd"))
    into(layout.buildDirectory.dir("install/connect"))
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}
