# 重登恢复协议（联调草案）

恢复不是普通登录。客户端只在原账号明确过期时调用，提交期间暂停普通同步。下述游标指本机实际应用的拉取游标，不能以推送响应中的最大序号代替。服务端只从零或同一授权范围内已记录的全局拉取起点继续记录 `next_seq`，也记录云端快照激活的水位；旧安装可通过完整拉取或云端快照激活建立可信基线。旧游标、空游标、授权范围变化后无法核验的游标按未知基线处理，不静默覆盖云端。超前游标有独立错误；待同步操作为空时，未知基线不妨碍重登。

| 路径 | 请求 | 结果 |
| --- | --- | --- |
| `POST /v1/auth/reauth` | `username`、`password`、`expected_user_id`、`device_id`、`request_id`、`base_seq`（可空）、`ops`（采用现有推送格式） | 无冲突返回登录资料及逐条回执；有冲突返回 `409` |
| `POST /v1/auth/reauth/resolve` | `resolution_token`，以及 `choices`（每项 `id`、`version`、`choice`：`local` 或 `cloud`） | 同上；相关云端值变化时返回最新完整冲突清单 |
| `POST /v1/auth/reauth/cloud` | 首次提供账号凭证、预期用户 ID、设备 ID、`request_id`；后续提供 `snapshot_token`、`after_seq`；均可指定 `limit` | `snapshot_token`、`server_seq`、`server_hlc`、`workspaces`、`ops`、`next_after_seq`、`has_more`；`ops` 采用现有拉取格式，带 `seq` |
| `POST /v1/auth/reauth/cloud/activate` | `snapshot_token` | 客户端完整下载并校验快照后请求激活；返回的会话必须等本机事务安装成功后才接纳 |

冲突响应有 `error`、`resolution_token`、`conflicts`。每项包含 `id`、`version`、`reason`、`workspace_id`、`entity_type`、`entity_id`、`field`、`op_ids`、`can_keep_local`；在有权查看且数据可得时包含 `entity_name`、`base_value`、`local_value`、`cloud_value`。草稿只能沿用 `id` 和 `version` 均相同的选择。

提交成功在普通登录资料之上返回 `server_seq`、`server_hlc`、`results`。逐条回执包含原 `op_id`，以及 `accepted`、`duplicate`、`discarded`、`replaced` 之一，按需带 `seq` 和 `replacement_op_id`。本机按全部回执确认，不重推已舍弃或被替代的旧操作；实际拉取后再推进拉取游标。

首次请求为同一尝试生成一个随机 `request_id`，网络重试继续使用它。短期恢复凭证不能用于普通接口；密码不落盘。快照分页和会话激活重新检查账号、设备和权限；客户端不得先清理旧数据再下载。
