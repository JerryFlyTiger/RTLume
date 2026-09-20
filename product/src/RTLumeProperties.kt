// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package dev.rtlume.build

import kotlinx.collections.immutable.persistentMapOf
// Required for `bundledPluginModules += …`: PersistentList has no member plus, only a top-level
// extension in this package, and Kotlin resolves extensions lexically. BaseIdeaProperties.kt:6
// imports it for the same operation.
import kotlinx.collections.immutable.plus
import org.jetbrains.intellij.build.ApplicationInfoProperties
import org.jetbrains.intellij.build.JetBrainsProductProperties
import org.jetbrains.intellij.build.LinuxDistributionCustomizer
import org.jetbrains.intellij.build.MacDistributionCustomizer
import org.jetbrains.intellij.build.WindowsDistributionCustomizer
import org.jetbrains.intellij.build.productLayout.CommunityModuleSets
import org.jetbrains.intellij.build.productLayout.ProductModulesContentSpec
import org.jetbrains.intellij.build.productLayout.productModules
import java.nio.file.Path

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

    imagesDirectoryPath = communityHome.resolve("rtlume-ide/images")

    productLayout.productImplementationModules = listOf(
      "intellij.platform.starter",
      "dev.rtlume.ide",
    )

    // M7b: minimal self-branded product, RTLume's own plugin is intentionally NOT bundled yet.
    //
    // TODO(M7c): decide how the RTLume plugin itself gets added to bundledPluginModules. Two routes
    // surveyed so far (see PLAN.md decision D8, spike capped at 60 tool calls):
    //   1. Move the plugin's sources into a monorepo module so PluginLayout's `mainModule` requirement
    //      (a module known to the intellij-community JPS/Bazel model) is satisfied directly.
    //   2. Escape hatch: keep the plugin building under Gradle as today, and pull its built artifact in
    //      via `withCustomAsset` on a PluginLayout, avoiding a move into the monorepo.
    // D8 says try (2) first to preserve the Gradle dev loop; fall back to (1) if that spike fails.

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
    }

    override fun getRootDirectoryName(appInfo: ApplicationInfoProperties, buildNumber: String): String = "RTLume.app"
  }

  // TODO(M7g): Linux customizer left minimal; deferred to M7g.
  override fun createLinuxCustomizer(projectHome: Path): LinuxDistributionCustomizer =
    object : LinuxDistributionCustomizer() {
      override fun getRootDirectoryName(appInfo: ApplicationInfoProperties, buildNumber: String): String = "rtlume"
    }

  override fun getOutputDirectoryName(appInfo: ApplicationInfoProperties): String = "rtlume"
}
