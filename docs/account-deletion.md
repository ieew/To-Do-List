# 账号永久删除

> 服务端实现：`server/app/features/account/`；安卓入口：设置 → 账号 → 永久删除账号。
> 协议端点见 `server-protocol.md`，本文只讲语义与边界。

## 一、删什么、留什么

| 数据 | 处理 |
| --- | --- |
| `users` 行 | 物理删除 |
| `refresh_tokens` / `reauth_*` / `dsh_devices` / `dsh_apps` | 物理删除 |
| `dsh_messages` / `dsh_acks` / `dsh_reminder_fires` | 物理删除（先删 ack 再删消息，外键顺序） |
| **独占工作区**（自己 owner 且无其他有效成员） | 连 `op_log` / `entities` / `snapshots` / `dsh_remind_index` / `workspaces` 一起物理删除 |
| **共享工作区**（自己不是 owner 或已删） | 只写一条 `membership.__removed` op，**op 一条不删** |
| 自己签发的未使用邀请码 | 撤销（`revoked_at`） |
| 历史 op 的 `actor_id` | **原样保留** |

两条边界是 merge 模型的硬约束，不是实现偷懒：

1. **共享工作区的 op 不能删**。那些 op 是别人投影的依据（谁建的任务、谁加的清单）。
   删掉会让别人的数据直接错乱。因此「永久删除账号」能做到账号彻底消失，
   但做不到「在所有工作区里痕迹全无」。
2. **不回溯改写历史 op**。已删用户查不回 `users` 行，
   由 `workspace_member.list_members` 在读取时降级显示为「匿名」。
   一次注销的代价不该是整张 `op_log` 的更新。

## 二、三步接口，密码只出现一次

```
GET  /v1/account/delete/preflight   → { can_delete, blocked[], last_admin, counts, ... }
POST /v1/account/delete/prepare     → 密码换 5 分钟一次性令牌
POST /v1/account/delete             → 令牌执行，单事务，失败全回滚
```

拆两步的理由：最终那次不可挽回的请求里**不带密码**。密码只在校验那一次出现。

## 三、两道安全闸

两处都在预检与执行时各查一次（预检到执行之间状态可能变）：

- **`delete_blocked`**：自己 owner 的工作区里还有其他有效成员。必须先转让所有权或移除成员，
  不能替别人决定数据归属。
- **`last_admin`**：自己是唯一还能用的管理员。删了就再没人能进管理面板。

**唯一用户场景下的既定取舍**：保留 `last_admin` 保护，即「只有一个账号时删不掉自己」。
出路是先册封另一个管理员，再删自己。预检会直接返回 `last_admin: true`，
界面在第一阶段就说清原因，不用等完倒计时才被拒。

## 四、安卓端三阶段确认

| 阶段 | 内容 | 为什么需要 |
| --- | --- | --- |
| 1 警告 | 删除数量、阻塞原因、建议导出备份；**强制 8 秒**才放行 | 点两下删掉整个账号不该太顺手 |
| 2 密码 | 换一次性令牌，失败可原地重试 | 证明操作者是账号本人 |
| 3 输入用户名 | 亲手打出账号名才能按下删除 | 密码只能证明「是你」，证明不了「你知道自己在删什么」 |

任何阶段「放弃」都只丢弃令牌，服务端没有任何变化。

执行成功后本地 `repository.resetForAccount(null)` 清库并退出登录。
**清库失败也照样登出**——不能停在「服务端已删、本地还在显示旧数据」的半截状态。

## 五、验证要点

`server/tests/test_account_delete.py` 覆盖：预检计数、`last_admin` 在预检即暴露、
成员阻塞时 prepare 与 delete 都被拒、密码错误、独占工作区连 op 一起清空、
用户名立即释放可重注册、共享工作区的 op 一条不少、成员列表不再包含被删账号。
