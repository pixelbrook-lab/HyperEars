package dev.hyperears.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class VersionOrderTest {
    @Test
    fun comparesReleaseVersionsNumerically() {
        assertTrue(VersionOrder.compare("2.10.0", "2.9.9") > 0)
        assertEquals(0, VersionOrder.compare("v2.2.1", "2.2.1+build.7"))
        assertTrue(VersionOrder.compare("2.2.1", "2.2.1-rc.1") > 0)
        assertTrue(VersionOrder.compare("2.2.1-rc.2", "2.2.1-rc.1") > 0)
    }

    @Test
    fun rejectsNonNumericReleaseTags() {
        assertFalse(VersionOrder.isValid("latest"))
        assertFalse(VersionOrder.isValid("2.x.1"))
        assertTrue(VersionOrder.isValid("v2.2.1"))
    }

    @Test
    fun parsesOnlyTheRepositoriesTrustedReleaseRedirect() {
        assertEquals(
            ReleaseInfo(
                version = "2.2.1",
                pageUrl = "https://github.com/pixelbrook-lab/HyperEars/releases/tag/v2.2.1",
            ),
            GitHubReleaseUrl.parse(
                "https://github.com/pixelbrook-lab/HyperEars/releases/tag/v2.2.1",
            ),
        )
        assertEquals(
            null,
            GitHubReleaseUrl.parse(
                "https://github.com/other/HyperEars/releases/tag/v99.0.0",
            ),
        )
        assertEquals(
            null,
            GitHubReleaseUrl.parse(
                "https://example.com/pixelbrook-lab/HyperEars/releases/tag/v99.0.0",
            ),
        )
    }

    @Test
    fun forkUpdatesUseTheirOwnSigningChannelAndNumericCustomBuildOrder() {
        val url = "https://github.com/pixelbrook-lab/HyperEars/releases/tag/v4.1.0-custom.5"
        assertEquals("4.1.0-custom.5", GitHubReleaseUrl.parse(url)?.version)
        assertTrue(VersionOrder.compare("4.1.0-custom.10", "4.1.0-custom.5") > 0)
        assertNull(GitHubReleaseUrl.parse(url.replace("pixelbrook-lab", "silverpoetry")))
        assertNull(GitHubReleaseUrl.parse(url.replace("github.com", "github.com:8000")))
    }
}
