package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.security.CandidateRoutes
import com.zz.platform.sd.hr.security.HttpPaths
import com.zz.platform.sd.hr.security.PublicJobRoutes
import kotlin.test.*

class HttpPathsTest {
    @Test fun `candidate and public routes resolve under both deployment prefixes`() {
        for (prefix in listOf("/hr/hr-server", "/hr/hr-server-test")) {
            assertTrue(PublicJobRoutes.isPublic(HttpPaths.relative("$prefix/hr/h5/jobPortal/search", prefix)))
            assertTrue(HttpPaths.relative("$prefix/hr/h5/candidatePortal/profile", prefix) in CandidateRoutes.privatePaths)
            assertTrue(HttpPaths.relative("$prefix/wechat/callback", prefix) in CandidateRoutes.oauthPaths)
            assertTrue(HttpPaths.relative("$prefix/candidate-assets/content", prefix) in CandidateRoutes.assetPaths)
        }
    }

    @Test fun `offer binary and candidate document routes are precisely delegated in deployment configuration`() {
        val routes = listOf("candidate-assets/offer-document", "hr/h5/candidatePortal/offerDocumentExport", "hr/h5/candidatePortal/offerDocumentStatus")
        for (route in routes) assertTrue(CandidateRoutes.delegated(route))
        assertFalse(CandidateRoutes.delegated("candidate-assets/unknown"))
        for ((name, config) in EnvironmentConfigurationFixtures.configurations()) {
            val exclusions = generateSequence(0) { it + 1 }.map { config.getProperty("zz.platform.sd.auth.sso-config.excludes[$it]") }.takeWhile { it != null }.filterNotNull().toList()
            for (route in routes) assertTrue("/$route" in exclusions, "$name must delegate /$route to its ticket or candidate guard")
            assertFalse(exclusions.any { "candidate-assets" in it && '*' in it })
        }
    }

    @Test fun `mismatched deployment prefixes cannot resolve as delegated routes`() {
        for ((prefix, other) in listOf("/hr/hr-server" to "/hr/hr-server-test", "/hr/hr-server-test" to "/hr/hr-server")) {
            assertFalse(CandidateRoutes.delegated(HttpPaths.relative("$other/hr/h5/candidatePortal/profile", prefix)))
            assertFalse(PublicJobRoutes.isPublic(HttpPaths.relative("${prefix}extra/hr/h5/jobPortal/search", prefix)))
        }
    }

    @Test fun `framework normalized paths and trailing context slashes remain supported`() {
        assertEquals("hr/h5/jobPortal/search", HttpPaths.relative("/hr/h5/jobPortal/search", "/hr/hr-server-test"))
        assertEquals("hr/h5/jobPortal/search", HttpPaths.relative("/hr/hr-server-test/hr/h5/jobPortal/search", "/hr/hr-server-test/"))
        assertEquals("hr/h5/jobPortal/search", HttpPaths.relative("/hr/h5/jobPortal/search", "/"))
    }
}
