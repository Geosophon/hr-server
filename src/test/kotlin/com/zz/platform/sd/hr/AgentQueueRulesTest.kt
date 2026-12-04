package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.ai.AgentOperationContext
import com.zz.platform.sd.hr.ai.AgentQueueRules
import com.zz.platform.sd.core.exception.ZZException
import kotlin.test.*

class AgentQueueRulesTest {
    @Test fun `completion outcomes distinguish failure timeout unknown and cancellation`() {
        assertEquals("failed",AgentQueueRules.outcome(IllegalStateException()))
        assertEquals("timeout",AgentQueueRules.outcome(java.net.http.HttpTimeoutException("synthetic")))
        assertEquals("unknown",AgentQueueRules.outcome(java.io.IOException()))
        assertEquals("cancelled",AgentQueueRules.outcome(java.util.concurrent.CancellationException()))
        assertEquals("blocked",AgentQueueRules.outcome(ZZException(503,"synthetic")))
    }
    @Test fun `restartable operation keys reuse each logical stage and clean thread state`() {
        assertNull(AgentOperationContext.nextKey())
        repeat(2){AgentOperationContext.run(123){assertEquals("operation:123:1",AgentOperationContext.nextKey());assertEquals("operation:123:2",AgentOperationContext.nextKey())}}
        assertFails{AgentOperationContext.run(456){error("synthetic")}}
        assertNull(AgentOperationContext.id())
    }
}
