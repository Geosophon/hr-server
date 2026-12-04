package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.AgentModels
import kotlin.test.*

class AgentModelsTest {
    @Test fun `ordered bindings retain long IDs and legacy single bindings`() {
        val id=100000000000000001L
        assertEquals(listOf(id,2L),AgentModels.inputIds(mapOf("modelIds" to listOf(id.toString(),"2"))))
        assertEquals(listOf(id),AgentModels.ids(mapOf("modelId" to id.toString(),"modelIds" to "[]")))
        assertEquals(listOf(2L,id),AgentModels.ids(mapOf("modelIds" to "[\"2\",\"$id\"]")))
        assertEquals(emptyList(),AgentModels.inputIds(mapOf("modelId" to "2","modelIds" to emptyList<String>())))
        for(raw in listOf("1,2",listOf("1","1"),listOf("0"),listOf("bad"),List(17){(it+1).toString()}))assertFailsWith<ZZException>{AgentModels.inputIds(mapOf("modelIds" to raw))}
    }
    @Test fun `round robin cycles in order and skips unavailable members without losing position`() {
        var cursor=0L
        val chosen=List(7){val index=AgentModels.next(3,cursor){true};cursor=((index+1)%3).toLong();index}
        assertEquals(listOf(0,1,2,0,1,2,0),chosen)
        assertEquals(2,AgentModels.next(3,1){it!=1})
        assertEquals(0,AgentModels.next(3,2){it==0})
        assertEquals(0,AgentModels.next(1,Long.MAX_VALUE){true})
        assertEquals(503,assertFailsWith<ZZException>{AgentModels.next(3,0){false}}.code)
        assertFailsWith<ZZException>{AgentModels.next(0,0){true}}
    }
    @Test fun `versions keep an immutable ordered pool with a legacy snapshot fallback`() {
        val a=mapOf("id" to "1","name" to "A");val b=mapOf("id" to "2","name" to "B")
        assertEquals(listOf(a,b),AgentModels.snapshots(mapOf("modelSnapshots" to listOf(a,b),"modelSnapshot" to a)))
        assertEquals(listOf(a),AgentModels.snapshots(mapOf("modelSnapshots" to "[]","modelSnapshot" to a)))
        assertEquals(emptyList(),AgentModels.snapshots(emptyMap()))
    }
}
