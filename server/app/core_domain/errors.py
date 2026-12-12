"""错误目录与统一异常。

`code` 为英文稳定标识，`message` 为中文可读文案；HTTP 状态与是否可重试由目录决定。
领域层不依赖 FastAPI，只暴露数据结构。
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any


@dataclass(frozen=True, slots=True)
class ErrorInfo:
    status: int
    retryable: bool
    message: str


ERRORS: dict[str, ErrorInfo] = {
    "invalid_request": ErrorInfo(400, False, "请求参数不合法"),
    "invalid_op_envelope": ErrorInfo(400, False, "同步数据格式不正确"),
    "invalid_username": ErrorInfo(400, False, "用户名需为 3–32 位字母、数字、下划线或短横线"),
    "weak_password": ErrorInfo(400, False, "密码长度需为 8–128 位"),
    "invalid_email": ErrorInfo(400, False, "邮箱格式不正确"),
    "unknown_entity_type": ErrorInfo(400, False, "未知的实体类型"),
    "unknown_field": ErrorInfo(200, False, "未知字段"),
    "invalid_operation": ErrorInfo(200, False, "该字段不支持此操作"),
    "invalid_value": ErrorInfo(200, False, "字段值不合法"),
    "unknown_list": ErrorInfo(200, False, "目标清单不存在"),
    "invalid_parent": ErrorInfo(200, False, "父任务无效或不属于该工作区"),
    "task_not_found": ErrorInfo(404, False, "任务不存在或已删除"),
    "step_not_found": ErrorInfo(404, False, "清单步骤不存在或已被移除"),
    "tree_conflict": ErrorInfo(409, False, "任务树已被其他设备修改，请重新打开后再试"),
    "tree_too_large": ErrorInfo(400, False, "分支节点过多，请分批删除"),
    "template_not_found": ErrorInfo(404, False, "模板不存在或已删除"),
    "invalid_template": ErrorInfo(400, False, "模板定义不合法"),
    "template_too_large": ErrorInfo(400, False, "模板超出节点或深度上限"),
    "revision_conflict": ErrorInfo(409, False, "模板已被其他设备修改，请重新加载后再保存"),
    "invalid_cron": ErrorInfo(400, False, "Cron 规则或时区不合法"),
    "invalid_public_key": ErrorInfo(400, False, "设备公钥格式不正确"),
    "device_key_missing": ErrorInfo(409, False, "设备尚未登记公钥"),
    "challenge_not_found": ErrorInfo(400, False, "挑战不存在，请重新获取"),
    "challenge_used": ErrorInfo(409, False, "挑战已使用，请重新获取"),
    "challenge_expired": ErrorInfo(400, False, "挑战已过期，请重新获取"),
    "invalid_signature": ErrorInfo(401, False, "设备签名校验失败"),
    "plan_not_found": ErrorInfo(404, False, "重演计划不存在或已删除"),
    "plan_source_missing": ErrorInfo(409, False, "计划来源（模板或任务）已不可用"),
    "plan_paused": ErrorInfo(409, False, "计划已暂停"),
    "plan_pause_pending": ErrorInfo(409, False, "暂停尚未生效，请等待执行方确认"),
    "plan_exhausted": ErrorInfo(409, False, "计划额度已用尽或已到截止时间"),
    "plan_expired": ErrorInfo(409, False, "计划已到截止时间"),
    "plan_blocked": ErrorInfo(409, False, "计划处于阻塞状态，请先修复挂载位置"),
    "plan_not_runnable": ErrorInfo(409, False, "计划当前不可执行"),
    "candidate_conflict": ErrorInfo(409, False, "离线候选 ID 冲突或已被占用"),
    "atomic_group_too_large": ErrorInfo(409, True, "原子组超出拉取上限，请联系管理员排查"),
    "request_not_found": ErrorInfo(404, False, "重演请求不存在"),
    "pause_not_pending": ErrorInfo(409, False, "没有等待确认的暂停"),
    "client_upgrade_required": ErrorInfo(426, False, "该工作区已启用增强功能，请先升级客户端"),
    "plan_target_unavailable": ErrorInfo(409, False, "挂载的分支已关闭或已删除"),
    "plan_executor_unavailable": ErrorInfo(409, False, "该计划由设备执行，当前无法在服务端生成"),
    "transfer_in_progress": ErrorInfo(409, False, "已有进行中的执行方交接"),
    "transfer_not_pending": ErrorInfo(409, False, "没有等待确认的交接"),
    "parent_cycle": ErrorInfo(200, False, "父子归属不能形成环"),
    "reserved_field": ErrorInfo(200, False, "该字段只能由执行命令写入"),
    "reserved_source": ErrorInfo(200, False, "同步数据来源不受支持"),
    "unknown_user": ErrorInfo(200, False, "目标用户不存在"),
    "entity_not_created": ErrorInfo(200, False, "实体尚未创建"),
    "entity_workspace_mismatch": ErrorInfo(200, False, "实体不属于该工作区"),
    "actor_mismatch": ErrorInfo(200, False, "操作者与登录身份不一致"),
    "hlc_too_far_ahead": ErrorInfo(200, False, "本机时间偏差较大，已按服务器时间校正"),
    "workspace_access_revoked": ErrorInfo(403, False, "权限已变更，此操作未生效"),
    "forbidden": ErrorInfo(403, False, "当前角色无权执行此操作"),
    "unauthorized": ErrorInfo(401, False, "请先登录"),
    "token_expired": ErrorInfo(401, True, "登录已过期，正在刷新"),
    "invalid_access_token": ErrorInfo(401, False, "登录状态无效，请重新登录"),
    "invalid_credentials": ErrorInfo(401, False, "用户名或密码错误"),
    "reauth_conflict": ErrorInfo(409, False, "请确认本机与云端的数据冲突"),
    "reauth_request_reused": ErrorInfo(409, False, "恢复请求内容不一致"),
    "reauth_expired": ErrorInfo(401, False, "恢复凭证无效或已过期"),
    "reauth_invalid_op": ErrorInfo(400, False, "待恢复操作无效"),
    "reauth_future_base": ErrorInfo(400, False, "拉取基线超出服务器游标"),
    "reauth_snapshot_stale": ErrorInfo(409, False, "授权已变化，请重新下载云端快照"),
    "reauth_snapshot_incomplete": ErrorInfo(409, False, "尚未下载完整云端快照"),
    "delete_blocked": ErrorInfo(409, False, "还有工作区需要先转让所有权或移除其他成员"),
    "delete_token_invalid": ErrorInfo(401, False, "删除确认无效，请重新验证密码"),
    "delete_token_used": ErrorInfo(409, False, "该删除确认已被使用"),
    "delete_token_expired": ErrorInfo(401, False, "删除确认已过期，请重新验证密码"),
    "invalid_refresh_token": ErrorInfo(401, False, "登录状态已失效，请重新登录"),
    "workspace_not_found": ErrorInfo(404, False, "工作区不存在"),
    "member_not_found": ErrorInfo(404, False, "成员不存在"),
    "account_not_found": ErrorInfo(404, False, "该账号尚未注册"),
    "snapshot_not_found": ErrorInfo(404, False, "找不到可用快照"),
    "device_not_found": ErrorInfo(404, False, "设备不存在或不属于当前账号"),
    "device_revoked": ErrorInfo(409, False, "设备已被吊销，请重新注册"),
    "invalid_credential": ErrorInfo(401, False, "设备凭证无效或已过期，请重新授权设备"),
    "username_taken": ErrorInfo(409, False, "该用户名已被占用"),
    "email_taken": ErrorInfo(409, False, "该邮箱已被占用"),
    "invite_required": ErrorInfo(400, False, "注册需要邀请码"),
    "invalid_invite_code": ErrorInfo(403, False, "邀请码无效"),
    "invite_expired": ErrorInfo(403, False, "邀请码已过期"),
    "invite_already_used": ErrorInfo(409, False, "邀请码已被使用"),
    "invite_not_found": ErrorInfo(404, False, "邀请码不存在"),
    "account_disabled": ErrorInfo(403, False, "账号已被禁用，请联系管理员"),
    "last_admin": ErrorInfo(409, False, "至少需要保留一个管理员"),
    "cannot_disable_self": ErrorInfo(409, False, "不能禁用自己"),
    "session_not_found": ErrorInfo(404, False, "会话不存在"),
    "last_owner": ErrorInfo(409, False, "至少需要保留一个所有者"),
    "cannot_remove_self": ErrorInfo(409, False, "不能移除自己"),
    "restore_too_large": ErrorInfo(409, False, "恢复范围过大，请使用更近的快照"),
    "payload_too_large": ErrorInfo(413, False, "同步数据过大，请分批提交"),
    "rate_limited": ErrorInfo(429, True, "操作过于频繁，请稍后重试"),
    "internal_error": ErrorInfo(500, True, "服务端内部错误，请重试"),
    "not_implemented": ErrorInfo(501, False, "该功能尚未实现"),
    "service_unavailable": ErrorInfo(503, True, "服务暂不可用，请稍后重试"),
}


def info_for(code: str) -> ErrorInfo:
    return ERRORS.get(code, ERRORS["internal_error"])


def error_payload(
    code: str,
    *,
    message: str | None = None,
    retryable: bool | None = None,
    details: Any = None,
    server_hlc: Any = None,
) -> dict[str, Any]:
    info = info_for(code)
    body: dict[str, Any] = {
        "code": code,
        "message": message or info.message,
        "retryable": info.retryable if retryable is None else retryable,
    }
    if details is not None:
        body["details"] = details
    if server_hlc is not None:
        body["server_hlc"] = server_hlc
    return body


class AppError(Exception):
    """可映射为 HTTP 响应的业务异常。"""

    def __init__(
        self,
        code: str,
        *,
        message: str | None = None,
        status: int | None = None,
        retryable: bool | None = None,
        details: Any = None,
        server_hlc: Any = None,
    ) -> None:
        info = info_for(code)
        self.code = code
        self.message = message or info.message
        self.status = status if status is not None else info.status
        self.retryable = info.retryable if retryable is None else retryable
        self.details = details
        self.server_hlc = server_hlc
        super().__init__(self.message)

    def payload(self) -> dict[str, Any]:
        return error_payload(
            self.code,
            message=self.message,
            retryable=self.retryable,
            details=self.details,
            server_hlc=self.server_hlc,
        )


class OpRejected(Exception):
    """逐条 op 的拒绝原因（不中断整批）。"""

    def __init__(
        self,
        code: str,
        *,
        message: str | None = None,
        server_hlc: Any = None,
    ) -> None:
        self.code = code
        self.message = message or info_for(code).message
        self.server_hlc = server_hlc
        super().__init__(self.message)

    def payload(self) -> dict[str, Any]:
        return error_payload(self.code, message=self.message, server_hlc=self.server_hlc)
