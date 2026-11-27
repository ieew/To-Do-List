# Android UI 与数据一致性规划（无定时器版）

> 状态：规划稿（待评审，未实现）
> 关联：[dsh-push-reliability-design.md](dsh-push-reliability-design.md) §2「事件是加速、状态是依据」

## 1. 现象

| 场景 | 结果 |
| --- | --- |
| App 在前台，插件写入任务 | 立即出现 ✅ |
| App 在后台，插件写入任务 | **不出现**，下拉刷新（跑一轮 sync）后才出现 ❌ |

已排除的可能（都实测过，不必重复调查）：

- 数据没写进去 —— 7 条 op 全在库、全部 `synced`
- 投影算不出来 —— 清单实体 `workspace_id` 正确、活跃工作区一致、`status` 缺失会默认 `todo`
- provider 不可用 —— `Provider{com.todo.android/.feature.ime.ImeTaskProvider}` 正常注册
- 写入报错 —— 插件日志 `已添加 task-c39926691ff1`

**数据层完全正常，问题只在「界面从后台恢复时的重新渲染」。**

## 2. 真正的根因

```kotlin
// TasksScreen.kt:86
val state by viewModel.state.collectAsStateWithLifecycle()
```

`collectAsStateWithLifecycle()` 在 `STOPPED` 时**取消收集**。于是：

1. App 切到后台 → 收集被取消
2. 这期间数据变了，`TasksViewModel.state`（Eagerly 的 StateFlow）**已经是最新值**
3. 恢复时 `collectAsStateWithLifecycle` 重新订阅，读到的「当前值」已经和缓存渲染的一致
4. 没有值变化 → 不触发重组 → 画面停在后台前那一帧

**根因不是「没有事件」，是「后台期间 UI 状态和 StateFlow 脱钩了」。**

所以解法不该是加定时器去反复核对，而是**让它们不脱钩**。

## 3. 设计目标

1. **不靠定时器**：不引入任何周期性唤醒。
2. **结构上消除**：让「后台期间状态不同步」这件事不可能发生，而不是事后补偿。
3. **零额外开销**：只做本来就该发生的赋值，不新增轮询、不新增磁盘读。
4. **可观测**：万一还有漏，能计数发现，不静默。

## 4. 方案：常驻收集 + 恢复对账

### 4.1 核心改动：后台也保持收集

```kotlin
// 之前
val state by viewModel.state.collectAsStateWithLifecycle()

// 之后
val state by viewModel.state.collectAsState()
```

`collectAsState()` 不感知生命周期，`STOPPED` 期间继续收集。于是后台期间：

- `TasksViewModel.state` 由 `combine(...)` 更新（本来就由 Eagerly 驱动，一直在跑）
- Compose 的 `mutableState` 同步跟到最新值
- 窗口不可见时 Compose 只更新状态、**跳过绘制**，恢复时直接按最新状态渲染

**为什么这不费资源**：数据本来就在后台变化（sync 在跑、provider 在写），StateFlow 的 `value` 本来就在更新。
收集者做的只是一次引用赋值（`state.value = it`）。没有定时器、没有轮询、没有额外 IO。
原来那个"取消收集"省下的也仅仅是这一次赋值。

### 4.2 前提校验

`TasksViewModel.state` 必须是 `SharingStarted.Eagerly`（当前就是）：

```kotlin
}.stateIn(viewModelScope, SharingStarted.Eagerly, TasksUiState())
```

如果某个页面用了 `WhileSubscribed`，`collectAsState()` 会**一直保持订阅**，让 upstream 常驻——
那种页面要单独评估（先不动，只改清单页）。

### 4.3 恢复对账（兜底 + 计量，零成本）

```kotlin
// TasksScreen 里
LifecycleResumeEffect(Unit) {
    viewModel.reconcileUi()
    onPauseOrDispose { }
}
```

```kotlin
fun reconcileUi() {
    val current = projection.value.revision
    if (current != uiRenderedRevision) {
        metrics.noteUiMismatch()   // 记录：说明收集没跟上
        uiRenderedRevision = current
    }
    uiTick.value += 1              // 参与组合，确保恢复时必读一次最新状态
}
```

- 只在 resume 时执行一次，**不是定时任务**。
- `uiTick++` 不碰业务数据，重复执行无副作用。
- `ui_mismatch` 计数是**诊断信号**：正常情况下应当恒为 0；非 0 说明 4.1 没生效。

### 4.4 版本标识

`WorkspaceProjection` 加一个字段：

```kotlin
val revision: Long   // = 参与投影的 op 的最大 row_id
```

- `row_id` 自增且单调，本地写入和服务端 pull 都会推进它，取一次是 O(1)。
- 用它是为了让「UI 渲染的是哪一版」可比较、可计量，而不是靠肉眼。
- 由 `OpRepositoryImpl.observeProjection()` 构建时传入：`rows.maxOfOrNull { it.rowId } ?: 0`。

### 4.5 事件层（保留，用于低延迟）

`OpRepositoryImpl.appendOps()` 里已有 `dataChangeListener.onChanged()`，规范化一下即可：

```kotlin
val dataChanges: SharedFlow<Long>   // emit 当前 revision
```

发射点：`appendOps()`（本地写入）、`applyPulled()`（服务端拉取）、`reset()`/工作区切换。
UI 订阅到就 `uiTick++`。

**注意**：这一层只负责「快」，正确性由 4.1 + 4.3 保证。它失效也不影响最终一致性。

## 5. 为什么这样覆盖得全，且不费资源

| 失效形态 | 谁兜住 | 代价 |
| --- | --- | --- |
| Room Flow 没 emit | 4.1 常驻收集 | 零 |
| 恢复时首次 emit 被吞 | 4.3 resume 对账 + `uiTick++` | 一次比较 |
| resume 回调没触发 | 4.1（状态早就同步好了） | 零 |
| 事件只在后台发出、UI 没收到 | 4.1（后台一直在收） | 零 |
| 工作区切换后内容全变但 revision 没变 | 切换点显式 `uiTick++` | 零 |
| **还有极端情况没覆盖** | `ui_mismatch` 计数增长 → 能发现 | 一次比较 |

**没有任何周期性任务。** 全部改动要么是"本来就在发生的赋值"，要么是"某个事件点上的 O(1) 比较"。

## 6. 改动清单

| 文件 | 改动 |
| --- | --- |
| `core/domain/.../Projection.kt` | `WorkspaceProjection` 加 `revision` |
| `core/data/.../OpRepositoryImpl.kt` | 构建投影传 `revision`；`appendOps`/`applyPulled`/`reset` 后 emit `dataChanges` |
| `core/data/.../OpRepository.kt` | 接口暴露 `dataChanges: SharedFlow<Long>` |
| `feature/tasks/.../TasksViewModel.kt` | `uiTick`、`uiRenderedRevision`、`reconcileUi()`；订阅 `dataChanges` |
| `feature/tasks/.../TasksScreen.kt` | `collectAsStateWithLifecycle()` → `collectAsState()`；`LifecycleResumeEffect` 调 `reconcileUi()` |
| `docs/android-implementation-notes.md` | 记录这个坑 |

只改清单页。日历/统计/详情沿用旧机制，验证通再决定要不要铺开。

## 7. 验收

1. **主场景**：App 退后台 → 插件添加 5 个任务（间隔 1 分钟）→ 切回，**不下拉**，5 个都在。
2. **长后台**：后台 30 分钟后切回，期间有新增/完成/删除，全部正确。
3. **进程被杀**：划掉 App → 插件添加 → 打开 App，正确（冷启动本来就该对）。
4. **指标**：以上场景跑完，`ui_mismatch` 必须为 0。非 0 就说明 4.1 没起效，回到问题。
5. **开销**：前台静置 10 分钟，无新增定时唤醒；`dumpsys batterystats` 里本 App 的 wakeup 数与改动前一致。

## 8. 风险与取舍

- **`collectAsState()` 的代价**：后台期间多一次"状态赋值"。相比原来的取消收集，成本是一次引用比较 + 可能的包装对象创建，量级可忽略；换来的是"后台永远不脱钩"。
- **`WhileSubscribed` 页面**：如果别的页面用 `collectAsState()`，会让 upstream 常驻。所以本次只动清单页，其余页逐个评估。
- **`revision` 用 `row_id`**：将来若清理旧 op，`max(row_id)` 仍单调，不受影响。
- **工作区切换**：revision 跨工作区共享，切换时必须显式 `uiTick++`（已列入改动清单）。
- **明确不做**：不加定时器/心跳、不做全局 DB 轮询、不让 UI 在后台重算投影。

## 9. 待确认

1. 只改清单页、其余页面后评估，是否接受？
2. `ui_mismatch` 计数放「我的 → 诊断」够不够？
3. 是否顺手把 `dataChanges` 事件层一起做（低延迟更好，但不是必需）？
