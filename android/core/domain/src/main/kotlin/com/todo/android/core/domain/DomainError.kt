package com.todo.android.core.domain

/**
 * 领域错误。`code` 为英文机器码，`message` 为可直接展示的中文文案。
 * 可重试（网络 / 429 / 5xx）与不可重试（4xx 业务）在类型上区分。
 */
sealed class DomainError(
    val code: String,
    message: String,
) : Exception(message) {
    val retryable: Boolean
        get() = this is Retryable

    sealed class Retryable(code: String, message: String) : DomainError(code, message) {
        class Network(message: String = "网络连接失败，请稍后重试") : Retryable("network_error", message)

        class RateLimited(message: String = "操作过于频繁，请稍后重试") : Retryable("rate_limited", message)

        class Server(message: String = "服务端内部错误，请重试") : Retryable("internal_error", message)
    }

    sealed class Terminal(code: String, message: String) : DomainError(code, message) {
        class Unauthorized(message: String = "请先登录") : Terminal("unauthorized", message)

        class Forbidden(message: String = "当前角色无权执行此操作") : Terminal("forbidden", message)

        class InvalidValue(message: String) : Terminal("invalid_value", message)

        class InvalidOp(message: String = "同步数据格式不正确") :
            Terminal("invalid_op_envelope", message)

        class NotFound(message: String = "资源不存在") : Terminal("not_found", message)

        /**
         * 任务树结构冲突：提交时看到的结构与命令期望不符，需要重新加载后再操作。
         *
         * 与「参数非法」分开是因为它不是用户输入错误，而是并发或另一端修改导致的结构漂移，
         * 界面应提示「已变化，请重试」而不是指责输入。
         */
        class TaskTreeConflict(code: String, message: String) : Terminal(code, message) {
            companion object {
                /** 直属完整子任务集合与提交时的预期不一致。 */
                fun childrenChanged(): TaskTreeConflict =
                    TaskTreeConflict("task_tree_conflict", "直属子任务已变化，请刷新后重试")

                /** 清单步骤已被移除或内容已被改写，提升命令不成立。 */
                fun subtaskChanged(): TaskTreeConflict =
                    TaskTreeConflict("subtask_changed", "该步骤已变化，请刷新后重试")

                /** 父子归属会构成环（选了自己或自己的后代）。 */
                fun parentCycle(): TaskTreeConflict =
                    TaskTreeConflict("parent_cycle", "不能挂到自己或自己的下级任务下")

                /** 目标任务不在当前工作区或已被删除。 */
                fun taskMissing(): TaskTreeConflict =
                    TaskTreeConflict("task_missing", "任务不存在或已被删除")
            }
        }

        /**
         * 原子组不完整：一页 pull 里的组 op 区间缺条目，整组不能半落库。
         *
         * 这不是用户输入错误：服务端本应整组返回，缺条意味着页被截断或服务端版本不匹配。
         * 客户端已停止本轮同步且没有留下半组，用户无需处理，下次同步会重新拉取。
         */
        class IncompleteAtomicGroup(message: String = "同步数据缺少完整操作组，已停止本次同步") :
            Terminal("incomplete_atomic_group", message)
    }

    companion object {
        /** 按服务端 `code` 归类；未知 code 一律按不可重试处理。 */
        fun fromCode(code: String, message: String): DomainError = when (code) {
            "network_error" -> Retryable.Network(message)
            "rate_limited" -> Retryable.RateLimited(message)
            "internal_error" -> Retryable.Server(message)
            "unauthorized", "actor_mismatch", "token_expired", "invalid_refresh_token" ->
                Terminal.Unauthorized(message)
            "forbidden", "workspace_access_revoked" -> Terminal.Forbidden(message)
            "workspace_not_found", "member_not_found", "account_not_found", "snapshot_not_found" ->
                Terminal.NotFound(message)
            else -> Terminal.InvalidValue(message)
        }
    }
}
