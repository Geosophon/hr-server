package com.zz.platform.sd.hr

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SystemComponentContractsTest {
    private val loader = javaClass.classLoader
    private val yaml = ObjectMapper(YAMLFactory()).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    private val json = ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    private fun resource(path: String): String = assertNotNull(loader.getResource(path), path).readText()
    private fun mapping(path: String) = yaml.readTree(resource(path))

    @Test
    fun `HR transfers resolve to real local default entries and packaged SQL settings`() {
        val hr = mapping("mappings/hr/hr-qw.yml")
        val platform = mapping("mappings/default-pc.yml")
        val manifest = json.readTree(resource("system-components-manifest.json"))
        for (entry in manifest["sqlSettings"]) {
            val bytes = assertNotNull(loader.getResource("dataset-settings/default/${entry["dataset"].asText()}.json")).openStream().use { it.readBytes() }
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals(entry["sha256"].asText(), digest, "Stale packaged resource ${entry["dataset"].asText()}")
        }
        for (key in manifest["mappingKeys"]) {
            val route = key.asText()
            assertEquals("default.pc.$route", hr[route]["transfer"]["to"].asText(), route)
            assertEquals("hrSystemTransferRouter", hr[route]["transfer"]["bean"].asText(), route)
            val target = assertNotNull(platform[route], route)
            for (entry in target["datasets"]) {
                val field = entry.fields().next()
                if (field.value.asText() == "sql") {
                    assertTrue(json.readTree(resource("dataset-settings/default/${field.key}.json")).isObject, field.key)
                }
            }
        }
        for (menu in listOf("userList", "constantList", "organization", "buttonList", "menuList", "roleList", "permission", "positionList", "rankList")) {
            assertNotNull(hr["$menu.search"], "Missing visible menu search: $menu")
        }
    }

    @Test
    fun `specialized component requests are bound beyond list CRUD`() {
        val platform = mapping("mappings/default-pc.yml")
        val required = mapOf(
            "userList.search" to listOf("user.list", "organization.tree"),
            "userList.audit" to listOf("user.audit"),
            "userList.oper001" to listOf("user.resetPassword"),
            "userIncrease.search" to listOf("user.list", "user.searchExisting", "role.list", "userRole.list", "organization.tree"),
            "organization.search" to listOf("organization.tree", "organization.members"),
            "organization.modify" to listOf("organization.save", "organization.move", "organization.toggleStatus"),
            "roleList.remove" to listOf("role.list", "role.tenantRoles", "role.roleScript"),
            "permission.oper001" to listOf("role.roleScript"),
            "menuIncrease.search" to listOf("menu.findMenuTree", "button.list", "busiComponent.list", "menu.menuButtonList", "menu.findByParent", "application.list", "menu.list", "menu.findMenuButtons"),
        )
        for ((route, ids) in required) {
            val actual = platform[route]["datasets"].flatMap { it.fieldNames().asSequence().toList() }
            assertTrue(actual.containsAll(ids), "$route missing ${ids - actual.toSet()}")
        }
    }
}
