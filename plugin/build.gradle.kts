import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask
import org.gradle.api.tasks.testing.logging.TestExceptionFormat

plugins {
    kotlin("jvm")
    id("org.jetbrains.intellij.platform")
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
    // Hosts org.jetbrains.intellij.deps.jflex:jflex, the JetBrains fork of
    // JFlex whose generated core (CharSequence-based buffer, codePointAt
    // overloads, etc.) actually matches idea-flex.skeleton. Plain
    // de.jflex:jflex from Maven Central does NOT match this skeleton: it
    // generates `char[] zzBuffer`-shaped code that fails to compile against
    // the skeleton's `CharSequence zzBuffer` (see PLAN.md §4 M1).
    maven("https://packages.jetbrains.team/maven/p/ij/intellij-dependencies")
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        // Item 4 of PLAN.md §4 M6 第 1 輪冷讀: without this, Kotlin's default
        // interface-compatibility mode (`enable`) still emits DefaultImpls-style
        // bridge overrides for *every* member of a Java interface with default
        // methods (e.g. platform's ToolWindowFactory) in any implementing
        // class, even members RtlumeHierarchyToolWindowFactory never actually
        // overrides - `verifyPlugin` then flags those synthetic bridges as
        // deprecated/experimental API usage. `no-compatibility` makes Kotlin
        // use real JVM 8 default methods instead, so only members this plugin
        // genuinely overrides show up.
        freeCompilerArgs.add("-jvm-default=no-compatibility")
    }
}

// Lexer generation (PLAN.md §3, §4 M1): plain JFlex + IntelliJ's own
// idea-flex.skeleton, run as a small JavaExec task, NOT the
// org.jetbrains.grammarkit Gradle plugin.
//
// Why: grammarkit's last published Gradle-plugin-portal release is
// 2023.3.0.4 (checked 2026-09-17: that's still `latest`/`release` in its
// maven-metadata.xml, unchanged since before this project's Gradle 9.7.1/
// IntelliJ Platform Gradle Plugin 2.19.0 stack existed). Depending on an
// unmaintained plugin against a much newer Gradle risked burning the
// test-fix budget on plugin-API incompatibilities rather than the lexer
// itself, so this project uses the documented fallback directly.
val jflex: Configuration = configurations.create("jflex")

dependencies {
    jflex("org.jetbrains.intellij.deps.jflex:jflex:1.10.17")

    testImplementation("junit:junit:4.13.2")

    intellijPlatform {
        intellijIdea(providers.gradleProperty("platformVersion"))

        // cocotb run configuration's test tree uses the platform SMTRunner (M22).
        bundledModule("intellij.platform.smRunner")
        bundledModule("intellij.platform.testRunner")
        bundledPlugin("com.intellij.modules.jcef")

        testFramework(TestFrameworkType.Platform)
    }
}

val generatedLexerDir = layout.buildDirectory.dir("generated/jflex")
val generatedLexerPackageDir = generatedLexerDir.map { it.dir("dev/rtlume/lang") }

val generateLexer = tasks.register<JavaExec>("generateLexer") {
    val flexFile = layout.projectDirectory.file("src/main/grammars/Rtlume.flex")
    val skeletonFile = layout.projectDirectory.file("src/main/grammars/idea-flex.skeleton")
    inputs.file(flexFile)
    inputs.file(skeletonFile)
    outputs.dir(generatedLexerPackageDir)

    classpath = jflex
    mainClass.set("jflex.Main")
    doFirst {
        generatedLexerPackageDir.get().asFile.mkdirs()
    }
    args = listOf(
        "--skel", skeletonFile.asFile.absolutePath,
        "--nobak",
        "-d", generatedLexerPackageDir.get().asFile.absolutePath,
        flexFile.asFile.absolutePath,
    )
}

sourceSets {
    main {
        java.srcDir(generateLexer.map { generatedLexerDir.get() })
    }
    test {
        // The product module (dev.rtlume.ide) has no test infrastructure of its own, so its value
        // tests run on the plugin's test classpath. Test source set only, never main.
        kotlin.srcDir("../product/src")
    }
}

// Vendored Surfer web build (bundled into the plugin zip / runIde sandbox, and fed to a test).
val surferWebDir = rootProject.layout.projectDirectory.dir("third_party/surfer-web")

tasks.test {
    // Print the full stack of a failing test into the console (and so into the gate log). build/test-results is
    // unreadable from the agent sandbox, so a flaky failure is otherwise left with only its one-line summary.
    testLogging {
        events("failed")
        exceptionFormat = TestExceptionFormat.FULL
    }
}

tasks.test {
    // SurferVendoredDistTest feeds the real vendored Surfer build to SurferDistLocator. Missing property fails the test.
    systemProperty("rtlume.test.vendoredSurferDir", surferWebDir.asFile.absolutePath)
    inputs.files(fileTree(surferWebDir))
        .withPropertyName("vendoredSurferDir")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

// RtlumeExternalProductResourceUrlsWiringTest reads these product files by relative path. Declare them
// as inputs, otherwise editing only them leaves :plugin:test UP-TO-DATE and the wiring check skipped.
tasks.test {
    inputs.files(fileTree("../product/resources"), file("../product/build/src/RTLumeProperties.kt"))
        .withPropertyName("productWiringFiles")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    // RtlumeRealDarkfieldTest reads the Darkfield binaries and two environment variables, and skips itself when they
    // are missing. Declare them as inputs, otherwise installing or rebuilding Darkfield (or changing the variables)
    // leaves :plugin:test UP-TO-DATE and the skipped/ran result stale. Missing files are fine for inputs.files
    // (recorded as absent). The UVM source dir is large, so only whether it exists is recorded.
    val darkfieldLsp = providers.environmentVariable("RTLUME_DARKFIELD_LSP")
        // The test reads an empty value as File(""), which is not a file, and skips. Here File("") would resolve to
        // the project dir and make all of plugin/ (build output included) an input, so map it to a missing path.
        .map { it.ifEmpty { "/nonexistent/empty-RTLUME_DARKFIELD_LSP" } }
        .orElse(providers.systemProperty("user.home").map { "$it/My_Projects/Darkfield/build/src/darkfield-lsp" })
    val darkfieldUvmSrc = providers.environmentVariable("RTLUME_DARKFIELD_UVM_SRC")
        .orElse(providers.systemProperty("user.home").map { "$it/My_Projects/Darkfield/third_party/uvm/src" })
    inputs.property("darkfieldLspEnv", providers.environmentVariable("RTLUME_DARKFIELD_LSP").orElse(""))
    inputs.property("darkfieldUvmSrcEnv", providers.environmentVariable("RTLUME_DARKFIELD_UVM_SRC").orElse(""))
    inputs.property("darkfieldUvmSrcExists", darkfieldUvmSrc.map { File(it).isDirectory })
    // darkfield-lsp finds darkfield-analyzer in its own directory.
    inputs.files(darkfieldLsp.map { File(it) }, darkfieldLsp.map { File(File(it).parentFile, "darkfield-analyzer") })
        .withPropertyName("darkfieldBinaries")
        .withPathSensitivity(PathSensitivity.ABSOLUTE)
}

intellijPlatform {
    // Names the distribution zip and sandbox plugin directory; defaults to the Gradle project name ("plugin").
    projectName = "RTLume"

    pluginConfiguration {
        id = "dev.rtlume"
        name = providers.gradleProperty("pluginName")
        version = providers.gradleProperty("pluginVersion")

        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
        }
    }

    pluginVerification {
        // Since 2025.3 (253) there's a single unified IntelliJ IDEA
        // distribution, so "IntelliJ IDEA" doubles as our non-Java-IDE
        // check's baseline; PyCharm (also unified since 253) is the actual
        // non-Java IDE that catches accidental Java-plugin API use
        // (PLAN.md §5).
        ides {
            create(IntelliJPlatformType.IntellijIdea, "2026.2.3")
            create(IntelliJPlatformType.PyCharm, "2026.2.2")
        }
        // PLAN.md §5: deprecated or internal API use must fail the gate, not
        // just show up in the report (M6 got 4 deprecated usages past a green
        // gate). Experimental API is still allowed: the Kotlin UI DSL's
        // textFieldWithBrowseButton is experimental and has no alternative.
        failureLevel = listOf(
            VerifyPluginTask.FailureLevel.COMPATIBILITY_PROBLEMS,
            VerifyPluginTask.FailureLevel.INVALID_PLUGIN,
            VerifyPluginTask.FailureLevel.DEPRECATED_API_USAGES,
            VerifyPluginTask.FailureLevel.SCHEDULED_FOR_REMOVAL_API_USAGES,
            VerifyPluginTask.FailureLevel.INTERNAL_API_USAGES,
            VerifyPluginTask.FailureLevel.OVERRIDE_ONLY_API_USAGES,
            VerifyPluginTask.FailureLevel.NON_EXTENDABLE_API_USAGES,
        )
    }
}

// Bundle the Surfer web build into the plugin as <plugin dir>/surfer/ (SurferDistLocator's third
// layer). Only the zip's prepareSandbox and runIde's own prepareSandbox_runIde (the IDE Gradle plugin
// registers a separate PrepareSandboxTask per run task; `from` is per task). prepareTestSandbox and
// prepareUiTestingSandbox are deliberately left alone so unit tests keep seeing "no dist".
// Files must stay byte-identical to upstream (SRI).
val bundledSandboxTasks = setOf("prepareSandbox", "prepareSandbox_runIde")
tasks.withType<PrepareSandboxTask>().matching { it.name in bundledSandboxTasks }.configureEach {
    val indexHtml = surferWebDir.file("index.html").asFile
    doFirst {
        if (!indexHtml.isFile) {
            throw GradleException("Surfer web build missing: $indexHtml (expected third_party/surfer-web/index.html)")
        }
    }
    from(surferWebDir) {
        into(pluginName.map { "$it/surfer" })
    }
}

// RTLume's own Apache-2.0 text travels in the plugin directory as <plugin dir>/LICENSE (repo root LICENSE).
// The plugin zip (and so a Marketplace upload) carries it, and the standalone IDE product copies the whole
// plugin directory to third-party-plugins/rtlume/, so it arrives there too with no product-side change.
// Same task set as Surfer above: not the test sandboxes.
tasks.withType<PrepareSandboxTask>().matching { it.name in bundledSandboxTasks }.configureEach {
    val rtlumeLicenseFile = rootProject.layout.projectDirectory.file("LICENSE").asFile
    doFirst {
        if (!rtlumeLicenseFile.isFile) {
            throw GradleException("RTLume LICENSE missing: $rtlumeLicenseFile (expected at the repo root)")
        }
    }
    from(rtlumeLicenseFile) {
        into(pluginName)
    }
}
