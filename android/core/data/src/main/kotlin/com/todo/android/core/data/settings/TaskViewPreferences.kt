package com.todo.android.core.data.settings

import com.todo.android.core.data.db.LocalPrefDao
import com.todo.android.core.data.db.LocalPrefEntity
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 复杂任务的展示方式。
 *
 * - [LIST] 列表（支持折叠与快捷编辑）；
 * - [GRAPH] 流程图（首版用缩进 + 连线表达父子归属）。
 *
 * 两种视图读取同一份树投影，操作结果一致。
 */
object TaskViewModes {
    const val LIST = "list"
    const val GRAPH = "graph"

    val all = listOf(LIST, GRAPH)

    /** 归一化：未知值一律视为「未设置」，交给下一优先级决定。 */
    fun normalize(raw: String?): String? = raw?.takeIf { it in all }
}

/**
 * 任务视图的个人偏好，**只存本机**（`local_prefs`）。
 *
 * 设计文档要求：优先级为「上次在该任务使用的视图」>「任务默认视图」>「个人全局默认」。
 * 前两者与全局默认都是本机偏好，绝不能写进共享的 `branch_view_default` 字段——
 * 那个字段是任务属性，改了会影响同一工作区的其他用户。
 *
 * 键包含账号、工作区与任务 ID，换账号或换工作区不会串味。
 */
@Singleton
class TaskViewPreferences @Inject constructor(
    private val dao: LocalPrefDao,
) {
    suspend fun lastUsed(accountKey: String, workspaceId: String, taskId: String): String? =
        TaskViewModes.normalize(dao.get(lastKey(accountKey, workspaceId, taskId)))

    /** 记住「刚才在这个任务里用了哪种视图」。临时切换不改任务默认值。 */
    suspend fun recordLastUsed(accountKey: String, workspaceId: String, taskId: String, mode: String) {
        val clean = TaskViewModes.normalize(mode) ?: return
        dao.put(LocalPrefEntity(key = lastKey(accountKey, workspaceId, taskId), value = clean))
    }

    /** 个人全局默认视图；没有设置过时回落到列表。 */
    suspend fun globalDefault(accountKey: String): String =
        TaskViewModes.normalize(dao.get(globalKey(accountKey))) ?: TaskViewModes.LIST

    suspend fun setGlobalDefault(accountKey: String, mode: String) {
        val clean = TaskViewModes.normalize(mode) ?: return
        dao.put(LocalPrefEntity(key = globalKey(accountKey), value = clean))
    }

    /**
     * 解析本次应使用的视图：上次使用 > 任务默认 > 全局默认。
     *
     * 纯函数，便于在 ViewModel 里与投影一起组合，也便于单测。
     */
    fun resolve(lastUsed: String?, taskDefault: String?, globalDefault: String?): String =
        TaskViewModes.normalize(lastUsed)
            ?: TaskViewModes.normalize(taskDefault)
            ?: TaskViewModes.normalize(globalDefault)
            ?: TaskViewModes.LIST

    private fun lastKey(accountKey: String, workspaceId: String, taskId: String): String =
        "task_view.last.$accountKey.$workspaceId.$taskId"

    private fun globalKey(accountKey: String): String = "task_view.global.$accountKey"
}
