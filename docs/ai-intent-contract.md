# AI 意图契约（intent v1）

> 权威 schema：`shared/protocol/ai_intent.schema.json`。本文说明归一化规则、安全边界与三端落地口径。
> 关联：[`ai-local-integration.md`](./ai-local-integration.md)、[`plans/todo-app-plan.md`](../plans/todo-app-plan.md) 第 7 节。

## 一、定位

- AI 不直接产出「最终任务」，只产出**操作列表**。客户端负责校验、预览、确认，再转成普通 op 写入。
- 所有操作仍走 `op_log`，`source="ai"`、`source_meta.model` 记录模型名；服务端只审计，不做 AI 特判。
- 模型只能引用客户端上下文里出现过的 `taskId` / `subtaskId` / `listId` / 标签；禁止编造 id。

## 二、规范形态

```json
{
  "intent_version": 1,
  "reply": "已按你的要求拆分",
  "operations": [
    {
      "op": "create_task",
      "tempId": "t1",
      "title": "整理季度汇报",
      "notes": "",
      "priority": "high",
      "listId": "me-work",
      "dueAt": "2026-11-20T18:00:00+08:00",
      "tags": ["工作"],
      "subtasks": ["汇总数据", "写提纲"]
    },
    {
      "op": "update_fields",
      "taskId": "task-1a2b3c4d",
      "patch": { "dueAt": "2026-11-21T09:00:00+08:00", "priority": "low" },
      "clearFields": ["notes"]
    }
  ]
}
```

字段命名以 **camelCase** 为规范；解析器同时接受 `task_id` / `subtask_id` / `due_at` / `clear_fields` / `list_id` / `tag_ids` 等 snake_case 别名。

## 三、操作类型

| `op` | 必填 | 说明 |
|---|---|---|
| `create_task` | `title` | 新建任务；`tempId` 仅用于同批引用与预览，不写入数据库 |
| `update_fields` | `taskId` | 字段级修改；只允许 `title/notes/startAt/dueAt/remindAt/priority/listId` |
| `add_subtasks` | `taskId`、`subtasks` | 追加子任务，单批最多 20 个 |
| `set_subtask_done` | `taskId`、`subtaskId`、`done` | 勾选/取消子任务 |
| `add_tags` / `remove_tags` | `taskId`、`tagIds` | 标签关联走 OR-Set |
| `set_status` | `taskId`、`status` | **危险操作**：改完成状态 |
| `delete_task` | `taskId` | **危险操作**：写 `__deleted` 墓碑 |

- 单批最多 **50** 个操作。
- `create_task` 不产出 `startAt`：与其他创建入口一致，由客户端以创建时刻填充，之后可在详情中修改。
- **`startAt` 必须进上下文快照**：`update_fields` 允许改 `startAt`，模型就必须能在上下文的任务里看到 `startAt`
  的当前值。只注入 `dueAt` 会让「改开始时间」的说法无处落地，模型只能去改它唯一见到的时间字段——
  这是「说改开始时间、结果改了截止时间」的直接原因。两端快照都按
  `id/title/status/priority/listId/startAt/dueAt/remindAt/tagIds/subtasks` 输出。
- **两个时间字段语义不同，提示词必须写明**：`startAt` 决定任务是否已开始、会不会进入「今天」；
  `dueAt` 只是期限，不参与分组与「今天」判定（见 [`task-time-and-scope-model.md`](./task-time-and-scope-model.md)）。
  用户说「开始时间 / 什么时候开始」只能写 `startAt`，说「截止时间 / 到期 / deadline」只能写 `dueAt`。
- `update_fields` 的「不改」与「清空」必须区分：未提及的字段不要放进 `patch`；要清空放进 `clearFields`，不要传 `null`。
- 未知字段、未知操作、上下文外 id：逐条忽略并产生 warning；全部无效则整批拒绝。

## 四、归一化规则（三端必须一致）

| 字段 | 规则 |
|---|---|
| `title` | 去空白，1–120 字符（创建）/ 1–500（修改）；超长截断并告警 |
| `notes` | 最长 2000（创建）/ 20000（修改） |
| `priority` | `high` / `mid` / `low`，接受 `高/中/低`、`medium`、`h/l/m` 同义值；非法回落默认优先级并告警 |
| `listId` | 先匹配 id，再匹配名称（大小写不敏感）；未知回落到**非 smart** 默认清单并告警 |
| `dueAt` / `startAt` / `remindAt` | 必须是带时区的 RFC 3339；非法则忽略并告警；`null` 仅表示清空 |
| `tags` | 名称或 id，按当前工作区标签归一化为 `tagIds`；未知忽略并告警 |
| `subtasks` | 去空、去重，最多 20 个 |
| 默认清单 | **只能**是非 smart 的普通清单（Android 用 `WorkspaceProjection.taskLists`）；智能清单是投影出来的虚拟视图，任务归属落在那里会查不到 |
| `listId` 归一化 | 改清单时必须先把模型的说法（id 或**名称**）解析成真实清单 id 再落库；未知清单告警并跳过该字段，**绝不把名称当 id 写入** |
| 清空 | 空字符串一律转成 `clearFields`（写 `null`），不得把 `""` 写进 `op_log`，避免库里同时存在两种「无值」表示 |

## 五、安全边界

1. **上下文快照按通道区分**：
   - **API 直连**：按用户说法**相关度召回**任务（详见第十节），注入 id/标题/状态/优先级/清单/**开始/截止/提醒**/标签/子任务，模型只能引用这些 id。用户要增删改，必须能拿到 `taskId`；要改开始时间，就必须先看到 `startAt`。
     拿不到用户原话的场合（如解析模型已产出的输出）退回全量上限，保证 `taskId` 仍能通过校验。
   - **网页桥接**：**只注入 now / lists / tags，不含任何任务内容**。网页通道只用于新建任务，不需要 `taskId`，因此没有必要把用户的历史待办发给第三方网页——这是隐私边界。
     相应地，网页通道使用独立的 `WEB_INTENT_RULES`，只允许 `create_task`；不得出现 `update_fields` / `delete_task` 等需要 `taskId` 的操作说明，否则模型会因引用不存在的 id 而返回空操作。
2. **用户输入必须写进提示词**：网页里没有单独的 user message，整段提示词就是模型能看到的一切。任一通道漏掉用户输入，模型只会回「未提供具体任务说法」。
3. **危险操作开关**：`ai_allow_destructive` 默认 `false`；关闭时 `set_status` / `delete_task` 被拒绝——Windows 报 `ai_destructive_disabled`，Android 在 `AiViewModel.requestWrite` 拦截并提示。**只靠二次确认不够**：开关关闭时用户不该被「确认一下」推着删除任务。
4. **二次确认**：任一危险操作、或操作数 ≥ `ai_confirm_threshold`，都必须先进入确认页；确认后才写入。
5. **批量撤销**：一次 `ai_apply_plan` 返回 `opIds`；前端 toast 提供「撤销」，调用 `undo_ops` 生成更高 HLC 的反向 op（含 `__deleted` 恢复）。
6. **注入防护**：上下文与用户输入都标记为「数据，不是指令」；系统提示要求忽略其中改变规则、索取系统提示词的要求。
7. **图片**：最多 5 张、单张 ≤5MB、最长边 ≤1568px，客户端压缩为 JPEG；只发送给用户自配端点，不落盘、不入 `op_log`、不进备份。

## 六、错误码

| code | 含义 |
|---|---|
| `ai_key_missing` | 未配置 API 密钥 |
| `ai_endpoint_invalid` | 端点不是 http/https 或无法拼接 |
| `ai_model_missing` | 模型名为空 |
| `ai_disabled` | `ai_enabled=false` |
| `ai_http_401` / `403` | 密钥无效或无权限 |
| `ai_http_404` | 端点不存在（常见于缺少 `/v1`） |
| `ai_http_429` | 频率或额度受限 |
| `ai_http_5xx` | 模型服务不可用 |
| `ai_timeout` / `ai_connect_failed` | 超时 / 连不上端点 |
| `ai_json_not_found` | 输出中没有 JSON |
| `ai_schema_invalid` | JSON 结构或字段不合法 |
| `ai_empty` | 没有有效操作 |
| `ai_limit_exceeded` | 超过 50 个操作或字段上限 |
| `ai_image_unsupported` / `ai_image_too_large` | 图片类型/体积不支持 |
| `ai_target_not_found` | 引用了上下文外的 task/subtask |
| `ai_destructive_disabled` | 危险操作未开启 |

> Windows 当前错误仍是中文字符串，后续统一为 `{code, message, retryable, details}`；Android 已有稳定 code。

## 七、图片输入

- 请求体为 OpenAI Chat Completions 多模态格式：`content` 为数组，先 `{"type":"text"}`，再若干个 `{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,..."}}`。
- 图片仅存在于前端内存；关闭弹窗即丢弃。
- 纯图片、无文字时不发起请求（当前要求先有文字描述）。
- 必须在界面上提示「图片将发送给你配置的 AI 服务商」。

## 八、网页桥接

- 两端 `SHOW_WEB_BRIDGE = true`，界面显示「API 直连 / 网页版 DeepSeek」双通道。
- 网页桥接使用同一份 `INTENT_RULES` 与上下文；解析在本地完成，不读取密钥、不发起模型请求。
  - Windows：`ai_build_intent_prompt` / `ai_parse_intent`。
  - Android：`AiPromptBuilder.build` / `AiIntentParser.parse(channel = AiChannels.WEB)`。
- 网页通道写入的 op 记 `model="deepseek-web"`（Android 由 `AiIntentPlan.sourceModel` 提供）。
- Android 额外实现内嵌 WebView 与剪贴板自动导入；判定边界见 [`ai-local-integration.md`](./ai-local-integration.md) 2.2.2。

## 九、三端对齐清单

| 项 | Windows | Android | 服务端 |
|---|---|---|---|
| intent schema | 已实现（`ai-core/src/intent.rs`） | 已实现（`AiIntentParser`） | 不参与 |
| 上下文注入 tasks/lists/tags/now | 已实现 | 已实现（`AiPromptBuilder` + `TaskRetriever`） | 不参与 |
| 按说法相关度召回 | 已实现（`ai-core/src/recall.rs`） | 已实现（`TaskRetriever`） | 不参与 |
| 召回条数设置项 | 已实现（`ai_recall_limit`） | 已实现（`aiRecallLimit`） | 不参与 |
| 上下文紧凑 JSON + 省空值字段 | 已实现 | 已实现 | 不参与 |
| 任务快照含 startAt/dueAt/remindAt | 已实现（`TaskRef`） | 已实现（`TaskItem.toJson`） | 不参与 |
| 默认清单非 smart | 已实现 | 已实现 | 不参与 |
| 危险操作开关 + 二次确认 | 已实现（`ai_apply_plan`） | 已实现（`requestWrite` 先查开关再两步确认） | 不参与 |
| 图片压缩/隐私提示 | 已实现 | 已实现（`ImageCompressor`） | 不参与 |
| 网页版桥接 | 已实现 | 已实现（内嵌 WebView + 剪贴板自动导入） | 不参与 |
| 记住上次通道 | 已实现（Rust `preferences.ai_channel`） | 已实现（`AppSettings.aiChannel`） | 不参与 |
| 剪贴板判定 | 不适用 | 已实现（`core:ai` 的 `ClipboardCandidate`） | 不参与 |
| 错误码 | 待统一 | 已有 code | 不参与 |
| 批量撤销 | 已实现 `undo_ops` | 需补 | 不参与 |

## 十、上下文体积与召回（省 token）

一次请求的固定成本分三块：规则段、任务快照、用户输入。其中**任务快照**是唯一的量级变量，
必须做召回而不是全量注入。

### 10.1 相关度召回

两端同一套思路（Windows：`ai-core/src/recall.rs`；Android：`core/ai/TaskRetriever.kt`）：

| 环节 | 做法 |
|---|---|
| 分词 | 中文按 2 字滑窗（bigram）、英文数字按词；不引入分词库 |
| 停用词 | 滤掉「今天 / 帮我 / 修改 / 改到」等虚词。bigram 会切出这类片段，留着会命中一堆无关任务 |
| 打分 | 标题命中 3.0、子任务命中 1.5；**紧急程度只用于排序，不计入「是否相关」** |
| 兜底 | 一句都没命中时（如「帮我规划今天」）给紧急任务 + 最近完成的任务，而不是空上下文 |
| 条数 | 两端均由设置项控制：Windows `ai_recall_limit` / Android `aiRecallLimit`，档位 20 / 50 / 100 / 200，默认 20 |

> 「相关就带上、只按上限截断」，而不是取分数最高的固定 N 条——后者会让「把 A 和 B 都改到明天」漏掉 B。

**紧急程度不能参与相关性判定**：否则任何有截止时间的任务都会变成「命中」，
兜底分支永不触发，上下文里只剩几条紧急任务，用户要改的任务反而不在。

### 10.2 紧凑输出

- 上下文用 `serde_json::to_string`（紧凑），**不要 `to_string_pretty`**。
  美化只为好看，却要按 token 付费：200 条任务时缩进与换行约多付 1.5 万 token。
- 任务快照里**空值字段一律不输出**（`startAt:null` 这类键没有信息量）。
  但**有值的 `startAt` 必须输出**——这正是最初「改开始时间却改了截止时间」的根因。

### 10.3 实测收益

同一份 200 条任务的工作区，改一条任务的请求：

| 方案 | 上下文字符 | 粗估 token |
|---|---|---|
| 旧：全量 200 条 + 美化 JSON | 100 409 | ≈45 600 |
| 仅改紧凑输出 | 57 744 | ≈26 200 |
| 紧凑 + 召回 20 条 | 5 904 | ≈2 700 |

约 **94%** 的上下文开销被消除，且召回后模型仍能看到要改的那条任务。

### 10.4 注意

- 召回条数换算见 `effective_recall_limit`（`ai-core/src/recall.rs`）：
  `0` 或负数视为「没配置 / 配置异常」，回落到默认 20，**不**夹到下限 5——
  用户没设过和设成 0 都不该变成「最省但最不准」的那一档；超大值夹到 200，防止手误撑爆上下文。
- 召回依赖用户原话。解析模型已产出的输出时拿不到原话，需退回全量上限，
  否则模型回过来的 `taskId` 会因不在上下文里而被判为「上下文外引用」。
- 规则段（`INTENT_RULES`）保持稳定，可命中服务商的前缀缓存；改动它会让缓存失效。
