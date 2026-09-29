package dev.rtlume.customization

import dev.rtlume.ide.RtlumeExternalProductResourceUrls
import junit.framework.TestCase

/**
 * M7f-2 SEVERE 1: pins down the URL values [RtlumeExternalProductResourceUrls] hands the
 * platform, and that the members RTLume has no resource for stay at the interface's `null`
 * default.
 */
class RtlumeExternalProductResourceUrlsTest : TestCase() {

    private val urls = RtlumeExternalProductResourceUrls()

    fun testBugReportUrlPointsToGitHubIssuesNewWithEncodedDescription() {
        val url = urls.bugReportUrl("hello world & stuff")
        assertEquals(
            "https://github.com/JerryFlyTiger/RTLume/issues/new?body=hello+world+%26+stuff",
            url.toExternalForm(),
        )
    }

    fun testTechnicalSupportUrlPointsToGitHubIssues() {
        val url = urls.technicalSupportUrl("ignored")
        assertEquals("https://github.com/JerryFlyTiger/RTLume/issues", url.toExternalForm())
    }

    fun testDownloadPageUrlPointsToGitHubReleases() {
        assertEquals("https://github.com/JerryFlyTiger/RTLume/releases", urls.downloadPageUrl.toExternalForm())
    }

    fun testUpdateMetadataUrlIsNull() {
        assertNull(urls.updateMetadataUrl)
    }

    fun testComputePatchUrlIsNull() {
        assertNull(urls.computePatchUrl(mockBuildNumber(), mockBuildNumber()))
    }

    fun testFeedbackReporterIsNull() {
        assertNull(urls.feedbackReporter)
    }

    fun testYouTubeChannelUrlIsNull() {
        assertNull(urls.youTubeChannelUrl)
    }

    fun testKeyboardShortcutsPdfUrlIsNull() {
        assertNull(urls.keyboardShortcutsPdfUrl)
    }

    fun testWhatIsNewPageUrlIsNull() {
        assertNull(urls.whatIsNewPageUrl)
    }

    fun testGettingStartedPageUrlIsNull() {
        assertNull(urls.gettingStartedPageUrl)
    }

    fun testHelpPageUrlIsNull() {
        assertNull(urls.helpPageUrl)
    }

    private fun mockBuildNumber() = com.intellij.openapi.util.BuildNumber.fromString("242.1")!!
}
