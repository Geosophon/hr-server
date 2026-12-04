package com.zz.platform.sd.hr.security

import com.zz.platform.sd.auth.dataset.sso.OrganizationDataset
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.core.model.ZZUrl
import com.zz.platform.sd.core.router.DatasetRouter
import com.zz.platform.sd.core.tool.SessionTool
import com.zz.platform.sd.core.transfer.TransferInfo
import com.zz.platform.sd.core.transfer.TransferRouter
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.noear.solon.annotation.Component
import org.noear.solon.annotation.Inject

/** HR reuses platform operations, while their data target is always the HR deployment. */
@Component(value = "hrSystemTransferRouter", typed = false)
open class HrSystemTransferRouter(private val datasets: DatasetRouter) : TransferRouter {
    @Inject private lateinit var sessions: SessionTool
    @Inject private lateinit var organizations: OrganizationDataset

    protected open fun currentTarget(): Pair<String?, String?> =
        sessions.getSessionTenant()?.tenantId to sessions.getSessionApplication()?.applicationId

    protected open fun memberIds(): Set<String> = RecruitmentDb.query(getSysDb(),
        "SELECT user_id FROM zz_tenant_application_user WHERE tenant_id=? AND application_id=?",
        listOf(HrSystemScope.TENANT, HrSystemScope.APPLICATION)).map { it["userId"].toString() }.toSet()

    protected open fun organizationTree(context: Context): Any = organizations.tree(context)

    override fun check(context: Context): Boolean = context.zzUrl.menuId in HrSystemScope.menus

    override fun transfer(context: Context): Any? = transfer(context, context.zzUrl)

    override fun transfer(context: Context, targetUrl: ZZUrl): Any? {
        if (targetUrl.applicationId != "default" || targetUrl.clientId != "pc" || targetUrl.menuId !in HrSystemScope.menus)
            throw ZZException(403, "HR 系统管理入口无效")
        if (currentTarget() != (HrSystemScope.TENANT to HrSystemScope.APPLICATION))
            throw ZZException(403, "请先进入 HR 应用 zz 租户")

        val scoped = Context(targetUrl, HrSystemScope.parameters(context.param))
        val result = datasets.route(targetUrl, scoped)
        if (result !is Map<*, *>) return result
        val output = result.entries.associate { it.key to it.value }.toMutableMap()
        // Organization structure belongs to the tenant; people must also belong to HR.
        if (output.containsKey("organization.tree")) output["organization.tree"] = organizationTree(scoped)
        val peopleKeys = listOf("organization.members", "user.searchExisting").filter(output::containsKey)
        if (peopleKeys.isNotEmpty()) {
            val allowed = memberIds()
            peopleKeys.forEach { key ->
                output[key] = (output[key] as? List<*>)?.filter { row ->
                    (row as? Map<*, *>)?.get("id")?.toString() in allowed
                } ?: emptyList<Any>()
            }
        }
        return output
    }

    override fun getTransfer(menuId: String, buttonId: String): TransferInfo? = null
    override fun getAllTransfers(): Map<String, TransferInfo> = emptyMap()
}

internal object HrSystemScope {
    const val APPLICATION = "hr"
    const val TENANT = "zz"
    val menus = setOf("userList", "userIncrease", "constantList", "constantIncrease", "organization",
        "buttonList", "menuList", "menuIncrease", "menuDetail", "roleList", "roleIncrease", "permission",
        "positionList", "rankList")

    fun parameters(input: Map<String, Any>): MutableMap<String, Any> {
        val explicit = input.keys.any { '.' in it }
        val result = input.mapValues { (key, value) ->
            when {
                key in setOf("applicationId", "application_id") -> APPLICATION
                key in setOf("tenantId", "tenant_id") -> TENANT
                '.' in key && value is Map<*, *> -> scope(value, addScope = true)
                else -> normalize(value) ?: value
            }
        }.toMutableMap()
        // Do not add flat parameters beside explicit datasets: that can execute an unrequested default operation.
        if (!explicit) {
            result["applicationId"] = APPLICATION
            result["tenantId"] = TENANT
            result.putAll(pageDefaults(result))
        }
        return result
    }

    private fun scope(input: Map<*, *>, addScope: Boolean): Map<String, Any?> {
        val result = input.entries.associate { (key, value) -> key.toString() to when (key) {
            "applicationId", "application_id" -> APPLICATION
            "tenantId", "tenant_id" -> TENANT
            else -> normalize(value)
        } }.toMutableMap()
        // SQL Dataset identifies a save by the exact { rows: [...] } envelope.
        if (addScope && input.keys != setOf("rows")) {
            result["applicationId"] = APPLICATION
            result["tenantId"] = TENANT
        }
        result.putAll(pageDefaults(result))
        return result
    }

    private fun pageDefaults(input: Map<String, Any?>): Map<String, Int> {
        // Shared lists initially send only page; Anyline must not receive a zero page size.
        val page = (input["page"] as? Number)?.toInt() ?: 0
        val pageSize = (input["pageSize"] as? Number)?.toInt() ?: 0
        return if (page > 0 && pageSize <= 0) mapOf("pageSize" to 20) else emptyMap()
    }

    private fun normalize(value: Any?): Any? = when (value) {
        is Map<*, *> -> scope(value, addScope = false)
        is List<*> -> value.map(::normalize)
        else -> value
    }
}
