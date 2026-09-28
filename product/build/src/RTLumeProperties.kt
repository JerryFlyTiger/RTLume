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

      val rtlumePluginDir = targetDir.resolve("third-party-plugins/rtlume")
      copyDirectoryRecursively(pluginDir, rtlumePluginDir)

      // verible-verilog-format / verible-verilog-lint / slang-server are only staged for arm64 --
      // dev/stage-rtlume-bundle.sh has no other arch's binaries to stage -- so on any other arch the
      // plugin ships without them and must fall back to resolving the tools on PATH instead.
      if (arch == JvmArchitecture.aarch64) {
        val nativeBinDir = bundle.resolve("bin-macos-arm64")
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
            "those tools are staged for arm64 only; the plugin must resolve them via PATH on this arch."
        )
      }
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

  // TODO(M7g): Linux customizer left minimal; deferred to M7g.
  override fun createLinuxCustomizer(projectHome: Path): LinuxDistributionCustomizer =
    object : LinuxDistributionCustomizer() {
      override fun getRootDirectoryName(appInfo: ApplicationInfoProperties, buildNumber: String): String = "rtlume"
    }

  override fun getOutputDirectoryName(appInfo: ApplicationInfoProperties): String = "rtlume"
}
