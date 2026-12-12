package org.freenet.androidnode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FreenetOpenLinkTest {
    private val sampleId = "7ccL6MDXc2wi4h14asbDgQ86EMsWZYgsj6QWGUCBgNnr"
    private val leadingOneId = "122f6AR7PyF8d8mhczuNQM4xrLtBf5t8g2iB7PEVT7KC"
    private val short43Id = "raAqMhMG7KUpXBU2SxgCQ3Vh4PYjttxdSWd9ftV7RLv"

    @Test
    fun rewritesStandardFreenetOpenLinksToLocalNode() {
        assertEquals(
            "http://127.0.0.1:7509/v1/contract/web/$sampleId/",
            FreenetOpenLink.toLocalUrl("https://freenet.org/open#$sampleId/"),
        )
        assertEquals(
            "http://127.0.0.1:7509/v1/contract/web/$sampleId/",
            FreenetOpenLink.toLocalUrl("https://freenet.org/open/#$sampleId/"),
        )
        assertEquals(
            "http://127.0.0.1:7509/v1/contract/web/$sampleId/",
            FreenetOpenLink.toLocalUrl("https://www.freenet.org/open#$sampleId/"),
        )
        assertEquals(
            "http://127.0.0.1:7509/v1/contract/web/$sampleId/",
            FreenetOpenLink.toLocalUrl("HTTPS://FREENET.ORG:443/OPEN#$sampleId/"),
        )
        assertEquals(
            "http://127.0.0.1:7509/v1/contract/web/$sampleId/",
            FreenetOpenLink.toLocalUrl("http://freenet.org:80/open?via=browser#$sampleId/"),
        )
    }

    @Test
    fun preservesSubpathsQueriesAndNestedAppFragments() {
        assertEquals(
            "http://127.0.0.1:7509/v1/contract/web/$sampleId/",
            FreenetOpenLink.toLocalUrl("https://freenet.org/open#$sampleId"),
        )
        assertEquals(
            "http://127.0.0.1:7509/v1/contract/web/$sampleId/#store=Ab3Kx9Qm2Zp7Rt4L",
            FreenetOpenLink.toLocalUrl(
                "https://freenet.org/open#$sampleId/#store=Ab3Kx9Qm2Zp7Rt4L",
            ),
        )
        assertEquals(
            "http://127.0.0.1:7509/v1/contract/web/$sampleId/#room=general",
            FreenetOpenLink.toLocalUrl("https://freenet.org/open#$sampleId#room=general"),
        )
        assertEquals(
            "http://127.0.0.1:7509/v1/contract/web/$sampleId/?tab=home",
            FreenetOpenLink.toLocalUrl("https://freenet.org/open#$sampleId?tab=home"),
        )
        assertEquals(
            "http://127.0.0.1:7509/v1/contract/web/$sampleId/posts/42?q=hello%20world#comment-7",
            FreenetOpenLink.toLocalUrl(
                "https://freenet.org/open?via=local#$sampleId/posts/42?q=hello%20world#comment-7",
            ),
        )
    }

    @Test
    fun handlesLeadingZeroAnd43CharContractIdsAndFreenetScheme() {
        assertEquals(
            "http://127.0.0.1:7509/v1/contract/web/$leadingOneId/",
            FreenetOpenLink.toLocalUrl("https://freenet.org/open#$leadingOneId/"),
        )
        assertEquals(
            "http://127.0.0.1:7509/v1/contract/web/$short43Id/#invite=abc",
            FreenetOpenLink.toLocalUrl("https://freenet.org/open#$short43Id/#invite=abc"),
        )
        assertEquals(
            "http://127.0.0.1:7509/v1/contract/web/$sampleId/",
            FreenetOpenLink.toLocalUrl("freenet:$sampleId/"),
        )
        assertEquals(
            "http://127.0.0.1:7509/v1/contract/web/$sampleId/app",
            FreenetOpenLink.toLocalUrl("freenet://$sampleId/app"),
        )
        assertTrue(FreenetOpenLink.isValidContractId("1".repeat(32)))
    }

    @Test
    fun acceptsAllDefaultFreenetSiteContractIds() {
        val prefix = "http://127.0.0.1:7509/v1/contract/web/"
        val contractSites = FreenetSites.defaults.filter { it.url.startsWith(prefix) }
        assertTrue(contractSites.isNotEmpty())
        for (site in contractSites) {
            val id = site.url.removePrefix(prefix).substringBefore('/')
            assertEquals(
                site.url,
                FreenetOpenLink.toLocalUrl("https://freenet.org/open#$id/"),
            )
        }
    }

    @Test
    fun rejectsUnrelatedHostsPathsAndMissingFragments() {
        assertNull(FreenetOpenLink.toLocalUrl(null as String?))
        assertNull(FreenetOpenLink.toLocalUrl(""))
        assertNull(FreenetOpenLink.toLocalUrl("https://freenet.org/open"))
        assertNull(FreenetOpenLink.toLocalUrl("https://freenet.org/open#"))
        assertNull(FreenetOpenLink.toLocalUrl("https://freenet.org/quickstart"))
        assertNull(FreenetOpenLink.toLocalUrl("https://freenet.org/open/extra#$sampleId/"))
        assertNull(FreenetOpenLink.toLocalUrl("https://evil-freenet.org/open#$sampleId/"))
        assertNull(FreenetOpenLink.toLocalUrl("https://freenet.org.evil.com/open#$sampleId/"))
        assertNull(FreenetOpenLink.toLocalUrl("https://freenet.org:8443/open#$sampleId/"))
        assertNull(FreenetOpenLink.toLocalUrl("http://freenet.org:443/open#$sampleId/"))
        assertNull(FreenetOpenLink.toLocalUrl("http://127.0.0.1:7509/v1/contract/web/$sampleId/"))
        assertNull(FreenetOpenLink.toLocalUrl("javascript:alert(1)#$sampleId/"))
    }

    @Test
    fun rejectsInvalidIdsAndUnsafeRestPayloads() {
        assertFalse(FreenetOpenLink.isValidContractId(""))
        assertFalse(FreenetOpenLink.isValidContractId("not-a-valid-id"))
        assertFalse(FreenetOpenLink.isValidContractId("0OIl".repeat(11)))
        assertFalse(FreenetOpenLink.isValidContractId("1".repeat(31)))
        assertFalse(FreenetOpenLink.isValidContractId("1".repeat(33)))

        assertNull(FreenetOpenLink.toLocalUrl("https://freenet.org/open#short/"))
        assertNull(FreenetOpenLink.toLocalUrl("https://freenet.org/open#/$sampleId/"))
        assertNull(FreenetOpenLink.toLocalUrl("https://freenet.org/open#$sampleId//evil.com"))
        assertNull(FreenetOpenLink.toLocalUrl("https://freenet.org/open#$sampleId/../../secret"))
        assertNull(FreenetOpenLink.toLocalUrl("https://freenet.org/open#$sampleId/a/%2e%2e/b"))
        assertNull(FreenetOpenLink.toLocalUrl("https://freenet.org/open#$sampleId/a/.%2E/b"))
        assertNull(FreenetOpenLink.toLocalUrl("https://freenet.org/open#$sampleId/./index.html"))
        assertNull(FreenetOpenLink.toLocalUrl("https://freenet.org/open#$sampleId/%00"))
        assertNull(FreenetOpenLink.toLocalUrl("https://freenet.org/open#$sampleId/%0d%0a"))
        assertNull(FreenetOpenLink.toLocalUrl("https://freenet.org/open#$sampleId/%7f"))
        assertNull(FreenetOpenLink.toLocalUrl("https://freenet.org/open#$sampleId/%2"))
        assertNull(FreenetOpenLink.toLocalUrl("https://freenet.org/open#$sampleId/%ZZ"))
        assertNull(
            FreenetOpenLink.toLocalUrl("https://freenet.org/open#$sampleId/" + "a".repeat(2000)),
        )
    }

    @Test
    fun extractsNormalizedContractRootAndNormalizesTrailingSlash() {
        val riverRoot = "http://127.0.0.1:7509/v1/contract/web/$short43Id/"
        val noSlash = riverRoot.trimEnd('/')
        assertEquals(riverRoot, FreenetOpenLink.contractRoot(riverRoot))
        assertEquals(riverRoot, FreenetOpenLink.contractRoot(noSlash))
        assertEquals(riverRoot, FreenetOpenLink.contractRoot("${riverRoot}room/1?a=1#msg"))
        assertEquals(riverRoot, FreenetOpenLink.contractRoot("$noSlash#room"))
        assertNull(FreenetOpenLink.contractRoot("http://127.0.0.1:7509/"))
        assertNull(FreenetOpenLink.contractRoot("https://freenet.org/open#abc/"))

        assertEquals(riverRoot, FreenetOpenLink.normalizeContractUrl(noSlash))
        assertEquals(
            "$riverRoot?board=tech#top",
            FreenetOpenLink.normalizeContractUrl("$noSlash?board=tech#top"),
        )
        assertEquals(riverRoot, FreenetOpenLink.normalizeContractUrl(riverRoot))
        assertEquals(
            "${riverRoot}board/tech",
            FreenetOpenLink.normalizeContractUrl("${riverRoot}board/tech"),
        )
        assertEquals(
            "http://127.0.0.1:7509/",
            FreenetOpenLink.normalizeContractUrl("http://127.0.0.1:7509/"),
        )
    }

    @Test
    fun checksWhetherContractRootIsAlreadySavedInFreenetSites() {
        val sites = FreenetSites.defaults + FreenetSite(
            name = "Share Saved",
            url = "https://freenet.org/open#$sampleId/",
        )
        assertTrue(
            FreenetSites.containsContractRoot(
                sites,
                "http://127.0.0.1:7509/v1/contract/web/$short43Id/",
            ),
        )
        assertTrue(
            FreenetSites.containsContractRoot(
                sites,
                "http://127.0.0.1:7509/v1/contract/web/$sampleId/#post=1",
            ),
        )
        assertFalse(
            FreenetSites.containsContractRoot(
                sites,
                "http://127.0.0.1:7509/v1/contract/web/11111111111111111111111111111111/",
            ),
        )
    }
}
