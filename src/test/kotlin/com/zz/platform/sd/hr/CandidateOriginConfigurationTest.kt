package com.zz.platform.sd.hr

import java.util.Properties
import kotlin.test.*

class CandidateOriginConfigurationTest {
    private val publicOrigin = "https://www.example.invalid"
    private fun candidateOrigins(config: Properties): List<String> =
        generateSequence(0) { it + 1 }.map { config.getProperty("hr.candidate.origins[$it]") }
            .takeWhile { it != null }.filterNotNull().toList()

    @Test fun `wechat test host is explicitly allowed without expanding to other sites`() {
        for ((name, config) in EnvironmentConfigurationFixtures.configurations()) {
            val origins = candidateOrigins(config)
            assertTrue(publicOrigin in origins, "$name must allow the deployed WeChat page origin")
            assertFalse(origins.any { '*' in it }, "$name must not use a wildcard")
            for (untrusted in listOf("null", "http://www.example.invalid", "https://evil.example", "https://www.zjsophon.com.evil.example", "https://other.example.invalid")) {
                assertFalse(untrusted in origins, "$name must reject $untrusted")
            }
        }
    }

    @Test fun `cors includes candidate origins and preserves both local frontends`() {
        for ((name, config) in EnvironmentConfigurationFixtures.configurations()) {
            val cors = config.getProperty("hr.web.allowed-origins").orEmpty().split(',').map(String::trim)
            assertTrue(candidateOrigins(config).isNotEmpty(), "$name must define candidate origins")
            assertTrue(cors.containsAll(candidateOrigins(config)), "$name CORS must include every candidate origin")
            for (port in listOf(1238, 1239)) for (host in listOf("127.0.0.1", "localhost")) {
                assertTrue("http://$host:$port" in cors, "$name must retain local $host:$port")
            }
            assertFalse(cors.any { '*' in it }, "$name CORS must not use a wildcard with credentials")
        }
    }
}
