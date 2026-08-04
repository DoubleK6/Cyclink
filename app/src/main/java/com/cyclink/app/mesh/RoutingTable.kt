package com.cyclink.app.mesh

import java.util.concurrent.ConcurrentHashMap

/**
 * 路由表 - OLSR 简化版
 *
 * 维护 2 跳范围内的邻居节点信息
 * 数据模型: nodeId -> NodeInfo
 */
class RoutingTable {

    data class NodeInfo(
        val nodeId: String,
        val isLeader: Boolean = false,
        val signalStrength: Int = 0, // RSSI
        val hopCount: Int = 0, // 跳数
        val lastSeen: Long = System.currentTimeMillis(),
        val nextHop: String? = null // 下一跳节点 ID（星型拓扑中即 Leader）
    )

    private val nodes = ConcurrentHashMap<String, NodeInfo>()

    /**
     * 添加或更新节点
     */
    fun updateNode(nodeId: String, info: NodeInfo) {
        nodes[nodeId] = info
    }

    /**
     * 移除节点
     */
    fun removeNode(nodeId: String) {
        nodes.remove(nodeId)
    }

    /**
     * 获取所有已知节点
     */
    fun getAllNodes(): List<NodeInfo> = nodes.values.toList()

    /**
     * 获取活跃节点数（心跳未超时）
     */
    fun getActiveNodeCount(): Int {
        val now = System.currentTimeMillis()
        return nodes.values.count { now - it.lastSeen < HEARTBEAT_TIMEOUT }
    }

    /**
     * 获取 Leader 节点
     */
    fun getLeader(): NodeInfo? {
        return nodes.values.find { it.isLeader }
    }

    /**
     * 获取下一跳节点（用于转发）
     */
    fun getNextHop(targetNodeId: String): NodeInfo? {
        return nodes[targetNodeId]?.nextHop?.let { nodes[it] }
    }

    /**
     * 获取信号最强的节点（用于 Leader 选举）
     */
    fun getStrongestNode(): NodeInfo? {
        return nodes.values.maxByOrNull { it.signalStrength }
    }

    /**
     * 清理超时节点
     */
    fun cleanup() {
        val now = System.currentTimeMillis()
        nodes.entries.removeAll { now - it.value.lastSeen > HEARTBEAT_TIMEOUT }
    }

    fun clear() {
        nodes.clear()
    }

    companion object {
        private const val HEARTBEAT_TIMEOUT = 5000L // 5 秒心跳超时
    }
}