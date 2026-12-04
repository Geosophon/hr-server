package com.zz.platform.sd.hr

import org.noear.solon.config.yaml.PropertiesYaml
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertNotNull

/** Always checks the public test fixture, plus private environment files when available. */
object EnvironmentConfigurationFixtures {
    fun configurations(): List<Pair<String, PropertiesYaml>> {
        val example = "app-dev.example.yml"
        val fixture = PropertiesYaml()
        assertNotNull(javaClass.getResourceAsStream("/$example"), "The test configuration fixture must exist")
            .use(fixture::loadYml)
        return listOf(example to fixture) + listOf("app-dev.yml", "app-test.yml").mapNotNull { name ->
            val path = Path.of("src/main/resources", name)
            if (Files.notExists(path)) null // Private environment files are not distributed.
            else name to PropertiesYaml().also { config -> Files.newInputStream(path).use(config::loadYml) }
        }
    }
}
