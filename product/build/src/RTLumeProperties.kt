// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package dev.rtlume.build

import kotlinx.collections.immutable.persistentMapOf
// Required for `bundledPluginModules += …`: PersistentList has no member plus, only a top-level
// extension in this package, and Kotlin resolves extensions lexically. BaseIdeaProperties.kt:6
// imports it for the same operation.
import kotlinx.collections.immutable.plus
import org.jetbrains.intellij.build.ApplicationInfoProperties
import org.jetbrains.intellij.build.BuildContext
import org.jetbrains.intellij.build.JetBrainsProductProperties
import org.jetbrains.intellij.build.JvmArchitecture
import org.jetbrains.intellij.build.LinuxDistributionCustomizer
import org.jetbrains.intellij.build.MacDistributionCustomizer
import org.jetbrains.intellij.build.WindowsDistributionCustomizer
import org.jetbrains.intellij.build.productLayout.CommunityModuleSets
import org.jetbrains.intellij.build.productLayout.ProductModulesContentSpec
import org.jetbrains.intellij.build.productLayout.productModules
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.stream.Collectors

/**
 * Skeleton copied from PyCharmCommunityProperties.kt / PyCharmPropertiesBase.kt (M7b).
 *
 * This class cannot compile or run outside the intellij-community module graph -- it is meant to be
 * dropped into (or symlinked as) a package under a intellij-community clone (see decision D7 in PLAN.md's
 * M7 section, and product/README.md for the build procedure).
 *
 * TODO(M7b): PyCharm extends a shared `PyCharmPropertiesBase` for values common to several PyCharm
 * flavors (base file name, welcome screen sizing, mavenArtifacts additions, etc). RTLume only has one
 * product, so this class extends `JetBrainsProductProperties` directly instead of introducing a
 * needless base class. Revisit if a second RTLume-based product ever appears.
 */
class RTLumeProperties(private val communityHome: Path) : JetBrainsProductProperties() {
  override val baseFileName: String
    get() = "rtlume"

  init {
    platformPrefix = "RTLume"
    applicationInfoModule = "dev.rtlume.ide"
    // PyCharm resolves paths like "python/build/images" against communityHome because python/ lives
    // directly inside the intellij-community checkout. Per D7 (PLAN.md), this repo's product/ is copied
    // or symlinked to <clone>/rtlume-ide/, so the same paths here are rooted at "rtlume-ide/".
    // TODO(M7b): confirm once a build actually runs -- if Bazel rejects a symlinked package and the
    // copy route is used instead, these stay correct, but the check has not happened yet.
    brandingResourcePaths = listOf(communityHome.resolve("rtlume-ide/resources"))
    // TODO(M7b): copied verbatim from PyCharmCommunityProperties; revisit these numbers once M7a
    // reports real memory usage for RTLume's actual bundled plugin set.
    customJvmMemoryOptions = persistentMapOf("-Xms" to "256m", "-Xmx" to "1500m")
    scrambleMainJar = false
    buildSourcesArchive = true
    // ProductProperties.useSplash defaults to false; without it the launcher never gets -Dsplash=true
    // (BuildContextImpl.kt:503-506) and the packaged splash is never shown. PyCharm and IDEA both set it.
    useSplash = true

    imagesDirectoryPath = communityHome.resolve("rtlume-ide/images")

    productLayout.productImplementationModules = listOf(
      "intellij.platform.starter",
      "dev.rtlume.ide",
    )

    // M7b: minimal self-branded product, RTLume's own plugin is intentionally NOT bundled yet.
    //
    // M7c: the RTLume plugin does NOT go through bundledPluginModules / PluginLayout at all -- it is
    // not built from a module known to the intellij-community JPS/Bazel model, and D8's `withCustomAsset`
    // escape hatch turned out not to be the route taken either. Instead it rides the platform's
    // third-party-plugins/ directory scan (PluginDescriptorLoader.kt:432-449 in the clone), which looks
    // for plugin roots directly under `<app>/Contents/third-party-plugins/` with no PluginLayout
    // involvement at build time. `createMacCustomizer()` below copies the plugin (and its native
    // executables) into that directory via `copyAdditionalFiles`, because `ProductProperties.
    // copyAdditionalFiles` runs against the shared distAllDir used by all three OSes (would drag the
    // arm64-only native binaries into Linux/Windows), while `MacDistributionCustomizer.
    // copyAdditionalFiles`'s targetDir is already the mac-only `Contents/` directory.

    // Appended, not assigned: the field already starts out as DEFAULT_BUNDLED_PLUGINS
    // (ProductModulesLayout.kt:60), and appending keeps working if the platform ever adds to it in
    // JetBrainsProductProperties' own init the way it already does for other fields.
    // The base list is the 15 shared core plugins -- IDEA_BUNDLED_PLUGINS, which is what drags in
    // Java/Kotlin/Maven/Gradle (BaseIdeaProperties.kt:14-60), is deliberately never referenced.
    productLayout.bundledPluginModules += listOf(
      "intellij.vcs.git",
      "intellij.terminal",
      "intellij.json",
      "intellij.yaml",
      "intellij.properties",
      "intellij.toml",
      "intellij.textmate.plugin",
      "intellij.editorconfig.plugin",
    )

    productLayout.skipUnresolvedContentModules = true

    // provided_modules_list is not skipped (M7f-1), and with buildAllCompatiblePlugins left at its
    // default `true` that step also builds every marketplace plugin compatible with RTLume
    // (BuildTasksImpl.kt:438-440), which died on intellij.android.plugin.descriptor. RTLume publishes
    // no plugins. The two flags go together: checkProductLayout() (BuildTasksImpl.kt:655-662) throws
    // when prepareCustomPluginRepositoryForPublishedPlugins is true, pluginModulesToPublish is empty
    // and buildAllCompatiblePlugins is false. MPS sets both (MPSProperties.kt:97-98). Guarded by
    // dev/preflight-product.sh check 19. RL-builtinModules.json is still produced.
    productLayout.prepareCustomPluginRepositoryForPublishedPlugins = false
    productLayout.buildAllCompatiblePlugins = false

    mavenArtifacts.forIdeModules = true
  }

  // RTLume needs no product fragment of its own. `CommunityProductFragments`'s existing fragments do
  // not fit -- `javaIdeBaseFragment()` bundles Java-specific extensions and `pycharmCoreFragment()`
  // references `intellij.pycharm.community` -- but the one thing every fragment ultimately provides is
  // the PlatformLangPlugin.xml include, and MPSProperties.kt:190 shows a product declaring that line
  // directly instead of going through a fragment. So this does the same.
  //
  // That include is not optional. Without it the build still succeeds: generator.kt:28-37 synthesises
  // `<id>com.intellij</id><name>IDEA CORE</name>` when `includesPlatformLangPlugin()` is false. What is
  // lost is everything else the file brings in -- WorkspaceModel, ProjectModel, Editor, Indexing,
  // Refactoring, and the only registration of `FolderProjectOpenProcessor` in the repository
  // (PlatformLangPlugin.xml:64). "Opens a folder as a project" is M7b's exit criterion, so leaving the
  // line out would produce a packaged IDE that builds cleanly and cannot do the one thing it is for.
  override fun getProductContentDescriptor(): ProductModulesContentSpec = productModules {
    moduleSet(CommunityModuleSets.ideCommon())
    moduleSet(CommunityModuleSets.rdCommon())

    deprecatedInclude("intellij.platform.resources", "META-INF/PlatformLangPlugin.xml")
    // M7f-3: ExternalProductResourceUrls override; must stay mirrored by an xi:include in
    // product/resources/META-INF/RTLumePlugin.xml (dev-mode reads that file instead of this spec).
    deprecatedInclude("dev.rtlume.ide", "META-INF/rtlume-customization.xml")

    alias("com.intellij.modules.rtlume")

    bundledPlugins(productLayout.bundledPluginModules)
  }

  // Derived from appInfo the way every other product derives it (ProductProperties.kt:172,
  // PyCharmCommunityProperties.kt:95-97): this names the config and cache directories, so hard-coding
  // it would make every future RTLume version share one directory -- the opposite of the point.
  override fun getSystemSelector(appInfo: ApplicationInfoProperties, buildNumber: String): String =
    "RTLume${appInfo.majorVersion}.${appInfo.minorVersionMainPart}"

  override fun getBaseArtifactName(appInfo: ApplicationInfoProperties, buildNumber: String): String = "rtlume-$buildNumber"

  // TODO(M7g): left at the defaults, which is NOT what the templates do -- PyCharm
  // (PyCharmCommunityProperties.kt:101-111) and IDEA (IdeaCommunityProperties.kt:229-242) both set
  // fileAssociations, installDirNameHandler and uninstallFeedbackUrl here. RTLume defers all of that
  // to M7g because Windows is not built at all today. Only `getRootDirectoryName` is left alone in
  // both templates too.
  override fun createWindowsCustomizer(projectHome: Path): WindowsDistributionCustomizer =
    object : WindowsDistributionCustomizer() {}

  // Brand images come from `imagesDirectoryPath` (set above) under the filenames the convention
  // expects -- mac/product.icns, mac/dmg_background.tiff, see ProductProperties.kt:90-107. The
  // per-customizer `icnsPath` / `dmgImagePath` fields are @Deprecated in MacDistributionCustomizer.kt
  // (:295, :333) in favour of exactly that directory, and PyCharmCommunityProperties sets neither, so
  // this does not set them either. M7e produces the actual files.
  override fun createMacCustomizer(projectHome: Path): MacDistributionCustomizer = object : MacDistributionCustomizer() {
    init {
      bundleIdentifier = "dev.rtlume.ide"
      // M7c: slang-server and the two verible binaries staged under third-party-plugins/rtlume/bin need
      // 'executable' permissions same as any other native launcher. generateExecutableFilesPatterns
      // (MacDistributionCustomizer.kt:421-441 in the clone) already covers the app's own MacOS/* binary
      // and appends `extraExecutables` verbatim (:440) without a root prefix, so the pattern below is
      // relative to the Contents/ directory just like the built-in "MacOS/*" pattern is. Appended, not
      // assigned, for the same reason as bundledPluginModules above -- extraExecutables starts out as
      // persistentListOf() (MacDistributionCustomizer.kt:319/142), so there is nothing to lose by adding
      // to it instead of replacing it.
      extraExecutables += listOf("third-party-plugins/rtlume/bin/*")
    }

    override fun getRootDirectoryName(appInfo: ApplicationInfoProperties, buildNumber: String): String = "RTLume.app"

    // M7c: this is the one hook (MacDistributionCustomizer.kt:417, default impl just calls
    // bundleRepairUtility) whose targetDir is documented -- and proven by MacDistributionBuilder.kt:181
    // (called with targetDir = targetPath) plus :131/:172 (macBinDir = targetPath.resolve("bin"),
    // layoutMacApp copies platform/build-scripts/resources/mac/Contents straight into macDistDir) -- to
    // be the mac distribution's `Contents/` directory itself, which is exactly where
    // third-party-plugins/ needs to land per PluginDescriptorLoader.kt:432-449 in the clone.
    override suspend fun copyAdditionalFiles(context: BuildContext, targetDir: Path, arch: JvmArchitecture) {
      super.copyAdditionalFiles(context, targetDir, arch)

      // Shared with the Linux customizer; see copyRtlumeFiles.
      copyRtlumeFiles(targetDir, arch, context, JvmArchitecture.aarch64, "bin-macos-arm64", "arm64")

      // Rebrand the macOS "About" / Finder Get Info copyright string. layoutMacApp (called at
      // MacDistributionBuilder.kt:172, before copyAdditionalFiles at :181) has already run
      // substitutePlaceholdersInInfoPlist (:341) by this point, which writes the final
      // "Copyright JetBrains s.r.o., (c) 2000-<year>" text into both targetDir/Info.plist and
      // every targetDir/Resources/*.lproj/InfoPlist.strings -- so targetDir already holds their
      // final paths and content, and this can do a plain find-and-replace on top.
      rebrandCopyrightStrings(targetDir)
    }
  }

  // Matches the exact text substitutePlaceholdersInInfoPlist (MacDistributionBuilder.kt) produces
  // from the "@@year@@" placeholder in platform/build-scripts/resources/mac/Contents/Info.plist
  // and .../Resources/*.lproj/InfoPlist.strings -- confirmed against a real built app's
  // Contents/Info.plist and all five Contents/Resources/*.lproj/InfoPlist.strings (identical
  // English-only "Copyright JetBrains s.r.o., (c) 2000-<year>" substring in every locale, even
  // ja/ko/zh which localize the surrounding text but not this clause). 2026 is RTLume's
  // copyrightStart (see RTLumeApplicationInfo.xml's <company>), written as a fixed year rather
  // than reusing the platform's dynamic "current year" substitution.
  private val jetBrainsCopyrightPattern = Regex("""Copyright JetBrains s\.r\.o\., \(c\) 2000-\d{4}""")
  private val rtlumeCopyrightText = "Copyright © 2026 RTLume"

  // Rewrites targetDir/Info.plist and every targetDir/Resources/*.lproj/InfoPlist.strings in
  // place, replacing the JetBrains copyright clause with RTLume's. error()s instead of silently
  // skipping a file that does not contain the expected text, so an upstream template change
  // (different wording, different placeholder) fails the build loudly instead of shipping an app
  // that still credits JetBrains.
  private fun rebrandCopyrightStrings(targetDir: Path) {
    val infoPlist = targetDir.resolve("Info.plist")
    rewriteCopyrightIn(infoPlist)

    val resourcesDir = targetDir.resolve("Resources")
    val stringsFiles = Files.walk(resourcesDir).use { paths ->
      paths.filter { it.toString().endsWith(".lproj/InfoPlist.strings") }.collect(Collectors.toList())
    }
    if (stringsFiles.isEmpty()) {
      error("no */InfoPlist.strings files found under $resourcesDir")
    }
    for (stringsFile in stringsFiles) {
      rewriteCopyrightIn(stringsFile)
    }
  }

  private fun rewriteCopyrightIn(file: Path) {
    if (!Files.exists(file)) {
      error("$file not found -- cannot rebrand its copyright string")
    }
    val original = Files.readString(file)
    if (!jetBrainsCopyrightPattern.containsMatchIn(original)) {
      error("$file does not contain the expected JetBrains copyright text -- cannot rebrand it")
    }
    val rebranded = jetBrainsCopyrightPattern.replace(original, rtlumeCopyrightText)
    Files.writeString(file, rebranded)
  }

  // Platform-independent part of both customizers' copyAdditionalFiles: the plugin, the One Dark Theme
  // plugin, and the license texts, all copied into <homeDir>/third-party-plugins/ and <homeDir>/license/.
  // homeDir is `Contents/` on macOS and the distribution root on Linux. The native tool directory is
  // passed by name (not resolved as a literal here) because it differs per platform; the "plugin",
  // "one-dark-theme" and "licenses" literals stay in this single place for dev/preflight-product.sh
  // checks 13/15/16.
  private fun copyRtlumeFiles(
    homeDir: Path,
    arch: JvmArchitecture,
    context: BuildContext,
    nativeArch: JvmArchitecture,
    nativeBinDirName: String,
    nativeArchLabel: String,
  ) {
    // Staging contract with dev/stage-rtlume-bundle.sh (dev/build-ide.sh runs it before the real
    // build): <communityHome>/out/rtlume-bundle/plugin/ is the plugin root (with lib/*.jar), and
    // .../bin-macos-arm64/ holds the three native executables. Kept in sync with dev/build-ide.sh by
    // dev/preflight-product.sh's "staging path literal" check.
    val bundle = communityHome.resolve("out/rtlume-bundle")
    val pluginDir = bundle.resolve("plugin")
    val pluginLibDir = pluginDir.resolve("lib")
    val hasPluginJars = Files.isDirectory(pluginLibDir) &&
      Files.list(pluginLibDir).use { jars -> jars.anyMatch { it.toString().endsWith(".jar") } }
    if (!hasPluginJars) {
      error(
        "RTLume plugin bundle not found at $pluginDir (or its lib/ has no .jar files) -- " +
          "run dev/stage-rtlume-bundle.sh first (dev/build-ide.sh does this automatically)."
      )
    }

    val rtlumePluginDir = homeDir.resolve("third-party-plugins/rtlume")
    copyDirectoryRecursively(pluginDir, rtlumePluginDir)

    // verible-verilog-format / verible-verilog-lint / slang-server are staged only for the one arch
    // each platform ships (arm64 for macOS, x64 for Linux) -- dev/stage-rtlume-bundle.sh has no other
    // arch's binaries to stage -- so on any other arch the plugin ships without them and must fall
    // back to resolving the tools on PATH instead.
    if (arch == nativeArch) {
      val nativeBinDir = bundle.resolve(nativeBinDirName)
      if (!Files.isDirectory(nativeBinDir)) {
        error(
          "RTLume native tool bundle not found at $nativeBinDir -- " +
            "run dev/stage-rtlume-bundle.sh first (dev/build-ide.sh does this automatically)."
        )
      }
      copyDirectoryRecursively(nativeBinDir, rtlumePluginDir.resolve("bin"))
    }
    else {
      context.messages.warning(
        "RTLume plugin bundled without slang-server/verible native tools on $arch -- " +
          "those tools are staged for $nativeArchLabel only; the plugin must resolve them via PATH on this arch."
      )
    }

    // The bundled default-dark-theme plugin. Pure resources, no native code, so unlike the
    // native tool binaries above this ships on every arch. Staging path kept
    // in sync with dev/stage-rtlume-bundle.sh by dev/preflight-product.sh's check 15 (parallel
    // to check 13 for the "plugin" path above).
    val oneDarkThemeDir = bundle.resolve("one-dark-theme")
    val oneDarkThemeLibDir = oneDarkThemeDir.resolve("lib")
    val hasOneDarkThemeJars = Files.isDirectory(oneDarkThemeLibDir) &&
      Files.list(oneDarkThemeLibDir).use { jars -> jars.anyMatch { it.toString().endsWith(".jar") } }
    if (!hasOneDarkThemeJars) {
      error(
        "One Dark Theme plugin bundle not found at $oneDarkThemeDir (or its lib/ has no .jar files) -- " +
          "run dev/stage-rtlume-bundle.sh first (dev/build-ide.sh does this automatically)."
      )
    }
    copyDirectoryRecursively(oneDarkThemeDir, homeDir.resolve("third-party-plugins/one-dark-theme"))

    // Platform license text: intellij-community's own LICENSE.txt/NOTICE.txt are not copied
    // into Contents/license/ by any upstream step (confirmed: a real build's Contents/license/
    // only has third-party notices -- javahelp, javolution, saxon, yourkit, the launcher, plus
    // third-party-libraries.{html,json} -- nothing naming the Apache-2.0 platform license
    // itself), so this adds them under names that cannot collide with those.
    // license/ is already created by layoutMacApp's launcher-third-party-libraries.html copy
    // (which runs before the macOS copyAdditionalFiles); on Linux the directory may not exist yet.
    // Created here defensively either way.
    Files.createDirectories(homeDir.resolve("license"))
    for (name in listOf("LICENSE.txt", "NOTICE.txt")) {
      val source = communityHome.resolve(name)
      if (!Files.exists(source)) {
        error("intellij-community $name not found at $source")
      }
      Files.copy(
        source,
        homeDir.resolve("license/intellij-community-$name"),
        StandardCopyOption.REPLACE_EXISTING,
      )
    }

    // The One Dark Theme plugin's own ISC license, fetched into the bundle alongside its jar
    // by dev/stage-rtlume-bundle.sh from licenses/one-dark-theme-LICENSE.txt.
    val oneDarkThemeLicense = oneDarkThemeDir.resolve("LICENSE.txt")
    if (!Files.exists(oneDarkThemeLicense)) {
      error("One Dark Theme LICENSE.txt not found at $oneDarkThemeLicense")
    }
    Files.copy(
      oneDarkThemeLicense,
      homeDir.resolve("license/one-dark-theme-LICENSE.txt"),
      StandardCopyOption.REPLACE_EXISTING,
    )

    // slang-server and verible ship no LICENSE/NOTICE in their release tarballs (confirmed:
    // M7f-1 listed both tarballs' contents), so their upstream license texts were fetched by
    // hand into licenses/ (see licenses/README.md for exact sources) and staged into
    // <bundle>/licenses/ by dev/stage-rtlume-bundle.sh, next to bin-macos-arm64/.
    val bundleLicensesDir = bundle.resolve("licenses")
    for (name in listOf(
      "slang-server-LICENSE.txt",
      "slang-server-THIRD-PARTY.txt",
      "verible-LICENSE.txt",
      "verible-THIRD-PARTY.txt",
    )) {
      val source = bundleLicensesDir.resolve(name)
      if (!Files.exists(source)) {
        error(
          "$name not found at $source -- " +
            "run dev/stage-rtlume-bundle.sh first (dev/build-ide.sh does this automatically)."
        )
      }
      Files.copy(
        source,
        homeDir.resolve("license/$name"),
        StandardCopyOption.REPLACE_EXISTING,
      )
    }
  }

  // Plain-JDK recursive copy for use from createMacCustomizer(). Deliberately not
  // org.jetbrains.intellij.build.io.copyDir: that helper lives in a module product/build does not
  // currently depend on (see product/build/BUILD.bazel / dev.rtlume.ide.build.iml), and pulling it in
  // could not be verified by a build on this machine.
  private fun copyDirectoryRecursively(source: Path, target: Path) {
    Files.walk(source).use { paths ->
      for (path in paths) {
        val destination = target.resolve(source.relativize(path).toString())
        if (Files.isDirectory(path)) {
          Files.createDirectories(destination)
        }
        else {
          Files.createDirectories(destination.parent)
          Files.copy(path, destination, StandardCopyOption.COPY_ATTRIBUTES, StandardCopyOption.REPLACE_EXISTING)
        }
      }
    }
  }

  // M7g-1: linux-x64 only. Same layout as macOS but rooted at the distribution root instead of
  // Contents/: <root>/third-party-plugins/rtlume/ and <root>/license/. LinuxDistributionBuilder.kt:106
  // calls copyAdditionalFiles(targetPath, arch, context) with targetPath = the distribution root.
  override fun createLinuxCustomizer(projectHome: Path): LinuxDistributionCustomizer =
    object : LinuxDistributionCustomizer() {
      init {
        // Patterns are relative to the distribution root (LinuxDistributionCustomizer.kt:188-211 appends
        // extraExecutables verbatim), same as the macOS entry relative to Contents/.
        extraExecutables += listOf("third-party-plugins/rtlume/bin/*")
      }

      override fun getRootDirectoryName(appInfo: ApplicationInfoProperties, buildNumber: String): String = "rtlume"

      // Parameter order differs from MacDistributionCustomizer's (context first there). The base
      // implementation bundles the repair utility, so it is kept, as on macOS.
      override suspend fun copyAdditionalFiles(targetDir: Path, arch: JvmArchitecture, context: BuildContext) {
        super.copyAdditionalFiles(targetDir, arch, context)
        copyRtlumeFiles(targetDir, arch, context, JvmArchitecture.x64, "bin-linux-x64", "x64")
      }
    }

  override fun getOutputDirectoryName(appInfo: ApplicationInfoProperties): String = "rtlume"
}
