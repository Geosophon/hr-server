package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.job.JobLocations
import com.zz.platform.sd.hr.job.JobRegion
import com.zz.platform.sd.core.exception.ZZException
import kotlin.test.*

class JobLocationsTest {
    private val regions=listOf(
        JobRegion("11","北京市","0","1"),JobRegion("1101","市辖区","11","2"),JobRegion("110101","东城区","1101","3"),
        JobRegion("33","浙江省","0","1"),JobRegion("3301","杭州市","33","2"),JobRegion("3302","宁波市","33","2"),
        JobRegion("330102","上城区","3301","3"),JobRegion("330203","海曙区","3302","3"),JobRegion("330205","江北区","3302","3"))
    @Test fun `multi city and county selections retain each parent and uncovered city scope`() {
        val input="""[{"provinceCode":"33","cityCodes":["3301","3302"],"countyCodes":["330203","330205"]},{"provinceCode":"11","cityCodes":["1101"],"countyCodes":["110101"]}]"""
        val (stored,title)=JobLocations.normalize(input,regions)
        assertEquals("浙江省 / 杭州市；浙江省 / 宁波市 / 海曙区、江北区；北京市 / 东城区",title)
        assertEquals(stored,JobLocations.normalize(stored,regions).first)
    }
    @Test fun `invalid hierarchy unknown codes and duplicate selections are rejected`() {
        for(input in listOf(
            """[{"provinceCode":"33","cityCodes":["1101"],"countyCodes":[]}]""",
            """[{"provinceCode":"33","cityCodes":["3301"],"countyCodes":["330203"]}]""",
            """[{"provinceCode":"33","cityCodes":["3302","3302"],"countyCodes":[]}]""",
            """[{"provinceCode":"33","cityCodes":["unknown"],"countyCodes":[]}]""",
            """[{"provinceCode":"33","cityCodes":[],"countyCodes":[]}]""",
            """[{"provinceCode":"33","cityCodes":["3302"],"countyCodes":[],"name":"伪造"}]""",
            "{}","invalid")) assertFailsWith<ZZException>{JobLocations.normalize(input,regions)}
    }
    @Test fun `legacy unstructured places remain representable without invented counties`() {
        assertEquals("[]" to "",JobLocations.normalize("",regions))
        assertEquals("[]" to "",JobLocations.normalize("[]",regions))
    }
}
