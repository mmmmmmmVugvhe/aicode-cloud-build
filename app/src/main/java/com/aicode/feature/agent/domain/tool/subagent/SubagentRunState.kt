package com.aicode.feature.agent.domain.tool.subagent

import com.aicode.feature.agent.domain.session.AgentRunSnapshot

/** 只解释运行记录；没有记录不等于成功，手动续跑以当前运行状态为准。 */
internal object SubagentRunState {
    fun resolve(active: Boolean, run: AgentRunSnapshot?): String = when {
        active || run?.running == true -> "running"
        run?.status == "error" -> "failed"
        run?.status == "cancelled" -> "stopped"
        run?.status == "success" -> "completed"
        else -> "unknown"
    }
}
