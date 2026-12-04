package com.zz.platform.sd.hr

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.zz.platform.sd.hr.security.CandidateRoutes
import kotlin.test.*

class OfferContractsTest {
    private fun read(path:String)=assertNotNull(javaClass.classLoader.getResource(path),path).readText()
    @Test fun `all offer routes and SQL resources are packaged without duplicate keys`() {
        val parser=ObjectMapper(YAMLFactory()).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        val qw=parser.readTree(read("mappings/hr/hr-qw.yml"));val h5=parser.readTree(read("mappings/hr/hr-h5.yml"))
        for(button in listOf("search","templates","increase","detail","save","preview","submitApproval","returnApproval","rejectApproval","approve","send","recordResponse","revoke","reopen","cancelAcceptance","exitToInterview","templateDetail","saveTemplate","setTemplateStatus","prepareAttachment","download"))assertNotNull(qw["offerList.$button"],button)
        for(button in listOf("offerDetail","offerRespond","offerDownload")){assertNotNull(h5["candidatePortal.$button"]);assertTrue("hr/h5/candidatePortal/$button" in CandidateRoutes.privatePaths);assertFalse("hr/h5/candidatePortal/$button" in CandidateRoutes.publicPaths)}
        val json=ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        for(name in listOf("offer.list","offer.templates")){val setting=json.readTree(read("dataset-settings/hr/$name.json"));for(column in setting["columns"])assertFalse(column["field"].asText().contains('_'))}
        assertTrue(qw["offerList.detail"]["datasets"].any{it.has("offer.interviewRecord")})
        assertTrue(qw["offerList.download"]["datasets"].any{it.has("offer.resumeDownload")})
        val approval=read("db/offer_approval_schema.sql")
        for(field in listOf("id bigint","founder bigint","founder_name varchar(200)","found_time timestamp","updater bigint","updater_name varchar(200)","update_time timestamp"))assertTrue(field in approval)
        assertTrue("hr_offer_approval_active" in approval)
        assertTrue("approval_round_id" in approval)
        val schema=read("db/offer_schema.sql")
        for(table in listOf("hr_offer","hr_offer_version","hr_offer_template","hr_offer_template_version")){val block=schema.substringAfter("CREATE TABLE IF NOT EXISTS $table (").substringBefore("\n);");for(field in listOf("id bigint","founder bigint","founder_name varchar(200)","found_time timestamp","updater bigint","updater_name varchar(200)","update_time timestamp"))assertTrue(field in block,"$table missing $field")}
    }
}
