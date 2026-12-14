import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmCompilerOptions
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask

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

// One test task at a time across modules (see the Test configuration below).
abstract class TestSlot : BuildService<BuildServiceParameters.None>
val testSlot = gradle.sharedServices.registerIfAbsent("testSlot", TestSlot::class) { maxParallelUsages.set(1) }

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
        // Latency and throughput assertions (NFR-2, the chaos suite) time real threads: test tasks take turns
        // instead of sharing the CPU with another module's suite. Compilation stays parallel.
        usesService(testSlot)
        maxHeapSize = "1g"
        testLogging {
            events("failed", "skipped")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = providers.gradleProperty("connect.showTestOutput").isPresent
        }
        // CI runs the chaos scenarios as their own job (`-Pconnect.excludeChaos` on the unit-test job).
        if (providers.gradleProperty("connect.excludeChaos").isPresent) filter { excludeTestsMatching("*ChaosTest") }
        // `-Dconnect.x=y` on the Gradle command line reaches the test JVM (e.g. connect.chaos.longDropMs=120000).
        System.getProperties().stringPropertyNames().filter { it.startsWith("connect.") }
            .forEach { systemProperty(it, System.getProperty(it)) }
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
        // invariantSeparatorsPath: on Windows relativeTo().path has backslashes and would never equal motionFile.
        fun matches(re: Regex) = src.flatMap { f -> re.findAll(f.readText()).map { f.relativeTo(rootDir).invariantSeparatorsPath }.toList() }
        val springs = matches(Regex("""\bspring\s*(<[^>(]*>)?\s*\("""))
        val tweens = matches(Regex("""\btween\s*\("""))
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

// ---------------------------------------------------------------------------
// ktlint + detekt — 08-dev-process "ktlint and detekt configured and passing".
// Both run as their CLIs from a dedicated configuration rather than as Gradle plugins, so neither drags its own
// Kotlin compiler version into the build (detekt 1.23 is built against Kotlin 2.0; this build uses 2.2).
// Rules: .editorconfig (ktlint) and config/detekt/detekt.yml. Vendored third-party code and the docs are not linted.
// ---------------------------------------------------------------------------
val ktlintCli: Configuration by configurations.creating
val detektCli: Configuration by configurations.creating
dependencies {
    ktlintCli("com.pinterest.ktlint:ktlint-cli:1.8.0") {
        attributes { attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL)) }
    }
    detektCli("io.gitlab.arturbosch.detekt:detekt-cli:1.23.8")
}
// No "!CONNECT/**": the docs hold no Kotlin, and on Windows (case-insensitive) that negation also dropped every
// dev/connect/... source file, so a local Windows lint passed what CI then failed.
val lintedKotlin = listOf("**/src/**/*.kt", "**/*.gradle.kts", "!**/build/**", "!third-party/**")

// Patterns go to ktlint on stdin, NUL-separated (its delimiter), never as arguments: the java launcher on Windows
// expands wildcard arguments itself.
fun JavaExec.ktlintPatterns() { standardInput = java.io.ByteArrayInputStream(lintedKotlin.joinToString("\u0000").toByteArray()) }

val ktlintCheck by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Checks Kotlin style with ktlint (.editorconfig)."
    classpath = ktlintCli
    mainClass.set("com.pinterest.ktlint.Main")
    jvmArgs("--add-opens=java.base/java.lang=ALL-UNNAMED")
    args("--relative", "--patterns-from-stdin")
    ktlintPatterns()
}
tasks.register<JavaExec>("ktlintFormat") {
    group = "formatting"
    description = "Fixes the ktlint violations that can be fixed automatically."
    classpath = ktlintCli
    mainClass.set("com.pinterest.ktlint.Main")
    jvmArgs("--add-opens=java.base/java.lang=ALL-UNNAMED")
    args("--format", "--relative", "--patterns-from-stdin")
    ktlintPatterns()
}
val detekt by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Static analysis with detekt (config/detekt/detekt.yml on top of the default rules)."
    classpath = detektCli
    mainClass.set("io.gitlab.arturbosch.detekt.cli.Main")
    val inputDirs = rootDir.listFiles().orEmpty()
        .filter { it.isDirectory && it.name !in setOf("build", "third-party", "CONNECT", "gradle", "docs") && !it.name.startsWith(".") }
        .map { it.name }
    args(
        "--input", inputDirs.joinToString(","),
        "--excludes", "**/build/**",
        "--config", "config/detekt/detekt.yml",
        "--build-upon-default-config",
        "--report", "html:build/reports/detekt/detekt.html",
        "--report", "txt:build/reports/detekt/detekt.txt",
    )
    val baseline = file("config/detekt/baseline.xml")
    if (baseline.exists()) args("--baseline", baseline.path)
}
tasks.register<JavaExec>("detektBaseline") {
    group = "verification"
    description = "Rewrites config/detekt/baseline.xml. Use only to drop entries that were fixed, never to absorb new findings."
    classpath = detektCli
    mainClass.set("io.gitlab.arturbosch.detekt.cli.Main")
    args(detekt.get().args!!.filterNot { it.startsWith("html:") || it.startsWith("txt:") || it == "--report" || it == "--baseline" ||
        it.endsWith("baseline.xml") } + listOf("--create-baseline", "--baseline", file("config/detekt/baseline.xml").path))
}

tasks.register("verifyArchitecture") {
    group = "verification"
    dependsOn(checkModuleBoundaries, checkDesignTokens, checkMotion, "checkWallClock", "checkAndroidApi")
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

// ---------------------------------------------------------------------------
// Android API floor for the JVM modules that run inside the Android service.
// core/daemon/plugins are plain kotlin("jvm") modules compiled against JDK 21, so Android lint never sees them —
// a `Path.of` (API 34) or `List.of` (API 30) there compiles fine and crashes on a minSdk-26 phone. This parses the
// constant pool of every class that ships in the APK's daemon and fails on any platform member newer than minSdk,
// using the SDK's own api-versions.xml.
// ---------------------------------------------------------------------------
val androidMinSdk = 26
val androidApiJars = listOf(
    ":third-party:noise-kotlin", ":core", ":api-model", ":api-client",
    ":plugins:files", ":plugins:ping", ":plugins:fleet", ":plugins:input", ":plugins:media", ":daemon",
)

val checkAndroidApi by tasks.registering {
    group = "verification"
    description = "Fails if code that runs on Android references a JDK API newer than minSdk $androidMinSdk."
    val jarTasks = androidApiJars.map { "$it:jar" }
    dependsOn(jarTasks)
    doLast {
        val sdk = java.util.Properties().apply { file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }
            .getProperty("sdk.dir") ?: System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
        val db = sdk?.let { s -> file(s).resolve("platforms").listFiles()?.filter { it.name.startsWith("android-") }
            ?.maxByOrNull { it.name.removePrefix("android-").toIntOrNull() ?: 0 }?.resolve("data/api-versions.xml") }
        if (db == null || !db.exists()) { logger.warn("checkAndroidApi: no Android SDK api-versions.xml — skipped"); return@doLast }

        class Api(val since: Int, val members: MutableMap<String, Int> = HashMap(), val supers: MutableList<String> = ArrayList())
        val apis = HashMap<String, Api>()
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(db)
        val classes = doc.getElementsByTagName("class")
        for (i in 0 until classes.length) {
            val c = classes.item(i) as org.w3c.dom.Element
            val api = Api(c.getAttribute("since").toIntOrNull() ?: 1)
            val kids = c.childNodes
            for (k in 0 until kids.length) {
                val e = kids.item(k) as? org.w3c.dom.Element ?: continue
                when (e.tagName) {
                    "method", "field" -> api.members[e.getAttribute("name")] = e.getAttribute("since").toIntOrNull() ?: api.since
                    "extends", "implements" -> api.supers += e.getAttribute("name")
                }
            }
            apis[c.getAttribute("name")] = api
        }

        fun memberSince(owner: String, key: String, seen: MutableSet<String> = HashSet()): Int? {
            if (!seen.add(owner)) return null
            val a = apis[owner] ?: return null
            a.members[key]?.let { return it }
            for (s in a.supers) memberSince(s, key, seen)?.let { return it }
            return if (owner != "java/lang/Object") memberSince("java/lang/Object", key, seen) else null
        }

        /** (owner, member, descriptor) for every class/method/field reference in a class file's constant pool. */
        fun refs(bytes: ByteArray): List<Triple<String, String, String>> {
            val inp = java.io.DataInputStream(bytes.inputStream())
            inp.skipBytes(8)
            val n = inp.readUnsignedShort()
            val utf = arrayOfNulls<String>(n); val tag = IntArray(n); val a = IntArray(n); val b = IntArray(n)
            var i = 1
            while (i < n) {
                tag[i] = inp.readUnsignedByte()
                when (tag[i]) {
                    1 -> utf[i] = inp.readUTF()
                    3, 4 -> inp.skipBytes(4)
                    5, 6 -> { inp.skipBytes(8); i++ }
                    7, 8, 16, 19, 20 -> a[i] = inp.readUnsignedShort()
                    9, 10, 11, 12, 17, 18 -> { a[i] = inp.readUnsignedShort(); b[i] = inp.readUnsignedShort() }
                    15 -> { inp.skipBytes(1); a[i] = inp.readUnsignedShort() }
                    else -> throw GradleException("bad constant pool tag ${tag[i]}")
                }
                i++
            }
            val out = ArrayList<Triple<String, String, String>>()
            for (j in 1 until n) when (tag[j]) {
                7 -> out += Triple(utf[a[j]]!!.removePrefix("[").trim('L', ';'), "", "")
                9, 10, 11 -> {
                    val owner = utf[a[a[j]]]!!
                    val nat = b[j]
                    out += Triple(owner, utf[a[nat]]!!, utf[b[nat]]!!)
                }
            }
            return out
        }

        val problems = sortedSetOf<String>()
        androidApiJars.forEach { path ->
            val jar = project(path).tasks.named("jar", Jar::class.java).get().archiveFile.get().asFile
            java.util.zip.ZipFile(jar).use { z ->
                z.entries().asSequence().filter { it.name.endsWith(".class") }
                    // Desktop-only code that the Android service never loads.
                    .filterNot { it.name.startsWith("dev/connect/daemon/desktop/") || it.name.startsWith("dev/connect/daemon/MainKt") }
                    .forEach { e ->
                        val from = e.name.removeSuffix(".class")
                        refs(z.getInputStream(e).readBytes()).forEach { (owner, name, desc) ->
                            if (owner.startsWith("java/lang/invoke/")) return@forEach // D8 desugars indy lambdas/concat
                            val api = apis[owner] ?: return@forEach                   // not a platform class
                            val since = if (name.isEmpty()) api.since else {
                                val key = if (desc.startsWith("(")) name + desc else name
                                memberSince(owner, key) ?: run { problems += "$path $from → $owner.$name$desc: not in the Android API"; return@forEach }
                            }
                            if (since > androidMinSdk) problems += "$path $from → $owner${if (name.isEmpty()) "" else ".$name$desc"}: API $since"
                        }
                    }
            }
        }
        // -Pconnect.apiCheckDeps: also report (not fail on) third-party jars the Android daemon ships with.
        if (providers.gradleProperty("connect.apiCheckDeps").isPresent) {
            val skip = listOf("jmdns", "sqlite-jdbc", "sqlite-driver", "jna", "slf4j-nop", "platform-windows", "kotlin-stdlib", "annotations")
            val deps = project(":daemon").configurations.getByName("runtimeClasspath").resolve()
                .filter { f ->
                    f.name.endsWith(".jar") && skip.none { f.name.startsWith(it) } &&
                        androidApiJars.none { p -> f.name.startsWith(project(p).name) }
                }
            val depProblems = sortedMapOf<String, MutableSet<String>>()
            deps.forEach { jar ->
                java.util.zip.ZipFile(jar).use { z ->
                    z.entries().asSequence().filter { it.name.endsWith(".class") && !it.name.startsWith("META-INF/versions/") }.forEach { e ->
                        refs(z.getInputStream(e).readBytes()).forEach { (owner, name, desc) ->
                            if (owner.startsWith("java/lang/invoke/")) return@forEach
                            val api = apis[owner] ?: return@forEach
                            val since = if (name.isEmpty()) api.since else memberSince(owner, if (desc.startsWith("(")) name + desc else name) ?: 999
                            if (since > androidMinSdk) {
                                val member = if (name.isEmpty()) "" else ".$name"
                                val level = if (since == 999) "absent" else "API $since"
                                depProblems.getOrPut(jar.name) { sortedSetOf() } += "$owner$member ($level) ← ${e.name.removeSuffix(".class")}"
                            }
                        }
                    }
                }
            }
            depProblems.forEach { (jar, ps) -> logger.lifecycle("[deps] $jar: ${ps.size} reference(s)\n    " + ps.take(12).joinToString("\n    ")) }
        }
        if (problems.isNotEmpty()) throw GradleException("Android API floor ($androidMinSdk) violations:\n  " + problems.joinToString("\n  "))
        logger.lifecycle("checkAndroidApi: OK (${androidApiJars.size} modules, minSdk $androidMinSdk)")
    }
}

// --- checkWallClock ---------------------------------------------------------------------------------------------
// 09-testing/strategy.md CLOCK_JUMP: intervals use System.nanoTime(); the wall clock is read only through
// dev.connect.core.time.WallClock, so the chaos suite can jump it and see every reader react.
val checkWallClock by tasks.registering {
    group = "verification"
    description = "Forbids direct wall-clock reads in core, plugins and the daemon."
    val roots = listOf("core/src/main", "plugins", "daemon/src/main").map { file(it) }
    // Sources only: `plugins/` also holds each plugin's build/ outputs, which other tasks write.
    inputs.files(roots.map { fileTree(it) { include("**/*.kt"); exclude("**/build/**") } })
    doLast {
        val bad = roots.flatMap { r -> r.walkTopDown().filter { it.isFile && it.extension == "kt" && "/src/main/" in it.invariantSeparatorsPath } }
            .filter { it.name != "WallClock.kt" }
            .flatMap { f ->
                f.readLines().mapIndexedNotNull { i, l ->
                    if (Regex("""System(\.|::)currentTimeMillis""").containsMatchIn(l)) "${f.relativeTo(rootDir)}:${i + 1}" else null
                }
            }
        if (bad.isNotEmpty()) {
            throw GradleException("Read the wall clock through WallClock.nowMs() (or use System.nanoTime() for intervals):\n" + bad.joinToString("\n"))
        }
        logger.lifecycle("checkWallClock: OK")
    }
}
