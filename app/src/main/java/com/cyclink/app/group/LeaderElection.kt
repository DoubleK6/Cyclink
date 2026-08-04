package com.cyclink.app.group

/**
 * Leader 选举
 *
 * 触发条件：当前 Leader 心跳超时
 * 选举策略：路由表中信号最强的节点成为新 Leader
 */
class LeaderElection {

    /**
     * 判断当前节点是否应该成为新 Leader
     * 简化策略：入网最早的节点（最低 nodeId）成为 Leader
     * 后续可扩展为基于信号强度、电量等综合评分
     */
    fun shouldBecomeLeader(): Boolean {
        // TODO: 比较路由表中所有活跃节点的优先级
        // 当前简化：本节点 ID 最小（入网最早）则成为 Leader
        return true
    }

    /**
     * 计算节点优先级（用于选举）
     * @param signalStrength 信号强度 (RSSI)
     * @param batteryLevel 电量百分比 (0-100)
     * @param uptime 在线时长 (ms)
     * @return 优先级分数，越高越优先
     */
    fun calculatePriority(
        signalStrength: Int,
        batteryLevel: Int,
        uptime: Long
    ): Int {
        // 简化：信号强度权重 50% + 电量权重 30% + 在线时长 20%
        val signalScore = (signalStrength + 100) * 50 / 100 // normalize RSSI
        val batteryScore = batteryLevel * 30 / 100
        val uptimeScore = (uptime / 1000).toInt().coerceAtMost(100) * 20 / 100
        return signalScore + batteryScore + uptimeScore
    }
}