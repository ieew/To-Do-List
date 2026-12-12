package com.todo.android.core.data.repository

/**
 * 一页 pull 的整组安装计划。纯计算，不碰数据库，便于用内存数据直接验证边界。
 *
 * [installable] 是本次唯一允许落库的 op（完整组 + 组外的普通 op），
 * 它们与 [cursor] 必须在同一个事务内生效。
 */
data class AtomicGroupPlan(
    val installable: List<PulledOp>,
    val cursor: Long,
    val completeGroups: List<PulledOpGroup>,
    val incompleteGroups: List<PulledOpGroup>,
)

/**
 * 原子组安装计划器。
 *
 * 关键约束只有两条：
 * 1. 组内 op 必须整组出现；缺一条就整组不写，绝不半组落库；
 * 2. 游标不能停在组中间，因此遇到不完整组时只推进到组起点之前，下一次 `since_seq` 会重拉整组。
 *
 * 不完整组之后的 op（包括后面的完整组）也一律不写：写进去也不会推进游标，
 * 下次重拉靠 op_id 幂等虽然不重复，但会让「本地已可见、游标却更小」的窗口变宽，没必要。
 */
object AtomicGroupInstall {
    /**
     * @param ops 本页 op（服务端按 seq 升序）
     * @param groups 本页涉及的组边界；旧服务端不返回时为空
     * @param sinceSeq 本页拉取时的游标（`since_seq`），游标绝不因计划而回退
     * @param nextSeq 服务端建议的下一页游标
     */
    fun plan(
        ops: List<PulledOp>,
        groups: List<PulledOpGroup>,
        sinceSeq: Long,
        nextSeq: Long,
    ): AtomicGroupPlan {
        if (groups.isEmpty()) {
            // 旧服务端：逐条安装，行为与未引入 groups 时完全一致。
            return AtomicGroupPlan(ops, maxOf(sinceSeq, nextSeq), emptyList(), emptyList())
        }
        val ordered = groups.sortedWith(compareBy({ it.startSeq }, { it.endSeq }))
        val incomplete = ordered.filterNot { isComplete(it, ops) }
        if (incomplete.isEmpty()) {
            return AtomicGroupPlan(ops, maxOf(sinceSeq, nextSeq), ordered, emptyList())
        }
        // 以最早的不完整组为边界：它之前的 op 才是可以安全提交的前缀。
        val boundary = incomplete.first().startSeq
        return AtomicGroupPlan(
            installable = ops.filter { it.seq < boundary },
            cursor = maxOf(sinceSeq, minOf(nextSeq, boundary - 1)),
            completeGroups = ordered.filter { it.endSeq < boundary },
            incompleteGroups = incomplete,
        )
    }

    /**
     * 组内必须覆盖 `[start_seq, end_seq]` 的每一个 seq。
     *
     * 同时校验 `op_count`：端上看到的区间长度与服务端声明不一致时宁可判不完整，
     * 也不要用一个自相矛盾的边界推进游标。
     */
    private fun isComplete(group: PulledOpGroup, ops: List<PulledOp>): Boolean {
        val expected = group.endSeq - group.startSeq + 1
        if (expected <= 0) return false
        if (group.opCount > 0 && group.opCount.toLong() != expected) return false
        val covered = ops.count { it.seq in group.startSeq..group.endSeq }
        return covered.toLong() == expected
    }
}
