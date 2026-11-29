package org.freenet.androidnode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SiteActivityNavigationTest {
    private val riverUrl =
        "http://127.0.0.1:7509/v1/contract/web/raAqMhMG7KUpXBU2SxgCQ3Vh4PYjttxdSWd9ftV7RLv/"
    private val atlasUrl =
        "http://127.0.0.1:7509/v1/contract/web/771DvtPMwt2PumPyrFvsz7fpvU1gogcmb5qtS1yYEEH9/"
    private val unknownUrl =
        "http://127.0.0.1:7509/v1/contract/web/7ccL6MDXc2wi4h14asbDgQ86EMsWZYgsj6QWGUCBgNnr/"

    @Test
    fun extractsNormalizedContractRoot() {
        assertEquals(riverUrl, SiteActivity.contractRoot(riverUrl))
        assertEquals(riverUrl, SiteActivity.contractRoot(riverUrl.trimEnd('/')))
        assertEquals(riverUrl, SiteActivity.contractRoot("${riverUrl}room/1?a=1#msg"))
        assertEquals(riverUrl, SiteActivity.contractRoot("${riverUrl.trimEnd('/')}#room"))
        assertNull(SiteActivity.contractRoot("http://127.0.0.1:7509/"))
        assertNull(SiteActivity.contractRoot("https://freenet.org/open#abc/"))
    }

    @Test
    fun detectsCrossContractVsSameContractAndFragmentNavigation() {
        assertTrue(SiteActivity.isDifferentContract(riverUrl, atlasUrl))
        assertTrue(SiteActivity.isDifferentContract("", atlasUrl))
        assertFalse(SiteActivity.isDifferentContract(riverUrl, "${riverUrl}settings"))
        assertFalse(SiteActivity.isDifferentContract(riverUrl, "$riverUrl#room=1"))

        assertTrue(SiteActivity.isSameDocumentFragmentNavigation(riverUrl, "$riverUrl#room=1"))
        assertTrue(
            SiteActivity.isSameDocumentFragmentNavigation("$riverUrl#room=1", "$riverUrl#room=2"),
        )
        assertFalse(SiteActivity.isSameDocumentFragmentNavigation(riverUrl, atlasUrl))
        assertFalse(
            SiteActivity.isSameDocumentFragmentNavigation(riverUrl, "${riverUrl}page2#top"),
        )
        assertFalse(SiteActivity.isSameDocumentFragmentNavigation(riverUrl, riverUrl))
    }

    @Test
    fun resolvesSavedSiteNameOrFallsBackToLoadingLabel() {
        val map = SiteActivity.buildSavedSiteNamesByRoot(
            FreenetSites.defaults + FreenetSite(
                name = "Share Saved",
                url = "https://freenet.org/open#7ccL6MDXc2wi4h14asbDgQ86EMsWZYgsj6QWGUCBgNnr/",
            ),
        )
        assertEquals(
            "River Chat",
            SiteActivity.loadingDisplayTitle("${riverUrl}#room=1", map, "Loading…"),
        )
        assertEquals(
            "Atlas",
            SiteActivity.loadingDisplayTitle(atlasUrl, map, "Loading…"),
        )
        assertEquals(
            "Share Saved",
            SiteActivity.loadingDisplayTitle(unknownUrl, map, "Loading…"),
        )
        assertEquals(
            "Loading…",
            SiteActivity.loadingDisplayTitle(
                "http://127.0.0.1:7509/v1/contract/web/11111111111111111111111111111111/",
                map,
                "Loading…",
            ),
        )
    }

    @Test
    fun notificationShimCoversPermissionRequestAndPermissionsQuery() {
        val js = SiteActivity.NOTIFICATION_SHIM_JS
        assertTrue(js.contains("SafeNotification.permission = 'denied'"))
        assertTrue(js.contains("SafeNotification.requestPermission"))
        assertTrue(js.contains("Promise.resolve('denied')"))
        assertTrue(js.contains("navigator.permissions.query"))
        assertTrue(js.contains("desc.name === 'notifications'"))
    }
}
