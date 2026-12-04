package com.zz.platform.sd.hr

import com.zz.platform.sd.core.dataset.IDataset
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.core.model.ZZUrl
import com.zz.platform.sd.core.router.DatasetRouter
import com.zz.platform.sd.hr.security.HrSystemScope
import com.zz.platform.sd.hr.security.HrSystemTransferRouter
import kotlin.test.*

class HrSystemScopeTest {
    private class CapturingDatasets(var result: Any? = emptyMap<String, Any>()) : DatasetRouter {
        var context: Context? = null
        override fun hasDataset(modelId: String, datasetId: String) = false
        override fun getDataset(modelId: String, datasetId: String): IDataset? = null
        override fun invoke(context: Context, modelId: String, datasetId: String): Any? = null
        override fun route(zzUrl: ZZUrl, context: Context): Any? { this.context = context; return result }
    }
    private class Router(datasets: DatasetRouter) : HrSystemTransferRouter(datasets) {
        var target: Pair<String?, String?> = "zz" to "hr"
        override fun currentTarget() = target
        override fun memberIds() = setOf("9007199254740993")
        override fun organizationTree(context: Context): Any = listOf(mapOf("id" to "zz-root"))
    }

    @Test fun `root defaults and conflicting tenant filters are replaced without mutating the request`() {
        val input = mapOf<String, Any>("role.roleScript" to mapOf("applicationId" to "default", "tenantId" to "platform", "requireConfig" to 1))
        val actual = HrSystemScope.parameters(input)
        assertEquals(mapOf("applicationId" to "hr", "tenantId" to "zz", "requireConfig" to 1), actual["role.roleScript"])
        assertEquals("default", (input["role.roleScript"] as Map<*, *>)["applicationId"])
        assertFalse("applicationId" in actual)
        assertFalse("tenantId" in actual)
    }

    @Test fun `explicit move must not create flat parameters that trigger organization save`() {
        val input = mapOf<String, Any>("organization.move" to mapOf("id" to "1", "targetId" to "2", "dropType" to "inner"))
        assertEquals(setOf("organization.move"), HrSystemScope.parameters(input).keys)
        assertEquals(mapOf<String, Any>("applicationId" to "hr", "tenantId" to "zz"), HrSystemScope.parameters(emptyMap()))
    }

    @Test fun `paged queries always have a positive size and preserve the requested page and size`() {
        for (size in listOf(null, 0, -1)) {
            val query = mutableMapOf<String, Any>("page" to 2)
            if (size != null) query["pageSize"] = size
            val scoped = HrSystemScope.parameters(mapOf("user.list" to query))["user.list"] as Map<*, *>
            assertEquals(2, scoped["page"])
            assertEquals(20, scoped["pageSize"])
            assertEquals("hr", scoped["applicationId"])
            assertEquals("zz", scoped["tenantId"])
        }
        val selected = HrSystemScope.parameters(mapOf("user.list" to mapOf("page" to 3, "pageSize" to 10)))["user.list"] as Map<*, *>
        assertEquals(3, selected["page"])
        assertEquals(10, selected["pageSize"])
        assertEquals(20, HrSystemScope.parameters(mapOf("page" to 2))["pageSize"])
        val detail = HrSystemScope.parameters(mapOf("user.list" to mapOf("id" to "1")))["user.list"] as Map<*, *>
        assertFalse("pageSize" in detail)
    }

    @Test fun `SQL save envelope keeps its rows only shape for operation detection`() {
        val input = mapOf<String, Any>("userRole.list" to mapOf("rows" to listOf(mapOf("id" to "1", "applicationId" to "default", "_op" to 8))))
        val scoped = HrSystemScope.parameters(input)["userRole.list"] as Map<*, *>
        assertEquals(setOf("rows"), scoped.keys)
        assertEquals("hr", (((scoped["rows"] as List<*>).single()) as Map<*, *>)["applicationId"])
    }

    @Test fun `row ownership is fixed while cross references retain their meaning`() {
        val input = mapOf<String, Any>("menu.list" to mapOf("rows" to listOf(mapOf(
            "application_id" to "other", "tenantId" to "other", "pApplicationId" to "default", "_op" to 2))))
        val actual = HrSystemScope.parameters(input)
        val row = (((actual["menu.list"] as Map<*, *>)["rows"] as List<*>).single() as Map<*, *>)
        assertEquals("hr", row["application_id"])
        assertEquals("zz", row["tenantId"])
        assertEquals("default", row["pApplicationId"])
        assertEquals(2, row["_op"])
    }

    @Test fun `wrong session context and non system targets cannot execute a dataset`() {
        val datasets = CapturingDatasets()
        val router = Router(datasets)
        val context = Context(ZZUrl("default", "pc", "userList", "search"))
        for (target in listOf("other" to "hr", "zz" to "other", null to null)) {
            router.target = target
            assertEquals(403, assertFailsWith<ZZException> { router.transfer(context) }.code)
            assertNull(datasets.context)
        }
        router.target = "zz" to "hr"
        assertEquals(403, assertFailsWith<ZZException> { router.transfer(Context(ZZUrl("default", "pc", "application", "search"))) }.code)
        assertNull(datasets.context)
    }

    @Test fun `organization and existing user results only expose HR members with precise string ids`() {
        val people = listOf(mapOf("id" to "9007199254740993", "name" to "HR member"), mapOf("id" to "2", "name" to "other app"))
        val datasets = CapturingDatasets(mapOf("organization.tree" to listOf(mapOf("id" to "platform-root")),
            "organization.members" to people, "user.searchExisting" to people))
        val context = Context(ZZUrl("default", "pc", "organization", "search"), mutableMapOf(
            "organization.tree" to emptyMap<String, Any>(), "organization.members" to emptyMap<String, Any>()))
        val result = Router(datasets).transfer(context) as Map<*, *>
        assertEquals(listOf(mapOf("id" to "zz-root")), result["organization.tree"])
        for (key in listOf("organization.members", "user.searchExisting")) assertEquals(listOf(people.first()), result[key])
        assertEquals(setOf("organization.tree", "organization.members"), datasets.context!!.param.keys)
    }
}
