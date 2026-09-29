package dev.rtlume.ide

import com.intellij.platform.ide.customization.ExternalProductResourceUrls
import com.intellij.util.Url
import com.intellij.util.Urls

/**
 * RTLume's [ExternalProductResourceUrls]. The platform's default implementation
 * (`LegacyExternalProductResourceUrls`) logs a `Logger.error` on every startup unless a product
 * overrides this service (M7f-2 SEVERE 1), and traverseUI (the search_index build step) fails on it
 * too. traverseUI's classpath has the product module's jar but not the plugin, so the override
 * lives here rather than in the plugin. It is registered in
 * `META-INF/rtlume-customization.xml`, pulled in by
 * `RTLumeProperties.getProductContentDescriptor()`'s `deprecatedInclude` and mirrored by an
 * xi:include in `RTLumePlugin.xml` for dev-mode.
 *
 * RTLume has no update server, issue tracker, or support form of its own beyond its GitHub
 * repository, so every member not backed by a GitHub URL is left at the interface's `null`
 * default (no patch downloads, no YouTube channel, no keyboard shortcuts PDF, no "What's New" or
 * "Getting Started" pages, no help topic resolver, no feedback reporter).
 */
class RtlumeExternalProductResourceUrls : ExternalProductResourceUrls {
  override val bugReportUrl: ((description: String) -> Url)
    get() = { description -> Urls.newFromEncoded("https://github.com/JerryFlyTiger/RTLume/issues/new?body=" + encode(description)) }

  override val technicalSupportUrl: ((description: String) -> Url)
    get() = { _ -> Urls.newFromEncoded("https://github.com/JerryFlyTiger/RTLume/issues") }

  override val downloadPageUrl: Url
    get() = Urls.newFromEncoded("https://github.com/JerryFlyTiger/RTLume/releases")
}

private fun encode(value: String): String =
  java.net.URLEncoder.encode(value, Charsets.UTF_8)
