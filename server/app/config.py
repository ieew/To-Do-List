"""服务端配置：环境变量前缀 TODO_SERVER_。"""

from __future__ import annotations

from pathlib import Path

from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict


class ServerSettings(BaseSettings):
    model_config = SettingsConfigDict(
        env_prefix="TODO_SERVER_",
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
    )

    db_path: Path = Field(default=Path("./data/server.sqlite3"))
    jwt_secret: str = ""
    admin_token: str = ""

    # 管理员引导：指定用户名提升为管理员；留空则提升最早注册的用户。
    # 空库时首个注册者自动成为管理员（免邀请码）。
    bootstrap_admin: str = ""

    access_ttl_minutes: int = 30
    refresh_ttl_days: int = Field(default=30, ge=15)

    max_ops_per_push: int = 500
    max_body_bytes: int = 1_048_576
    hlc_max_future_ms: int = 300_000

    # 重演调度器：默认开启，每 recurrence_interval_s 秒扫描一次到点计划。
    recurrence_scheduler_enabled: bool = True
    recurrence_interval_s: float = 30.0

    snapshot_every_ops: int = 500
    restore_max_ops: int = 5_000
    default_workspace_name: str = "我的空间"

    backup_dir: Path = Field(default=Path("./data/backups"))
    # 鉴权接口（/v1/auth/*，含登录/注册/刷新令牌）按 IP 的滑动窗口限额：200 次/分钟。
    # 2026-11-29 按用户要求从 10 放宽 20 倍——Web 面板每次操作都会刷新令牌，10 次/分钟
    # 太紧，正常使用就会报「操作过于频繁」。仍保留兜底，防止暴力猜密码。
    auth_rate_limit: int = 200
    log_level: str = "info"

    bind_host: str = "127.0.0.1"
    port: int = 8000

    cors_origins: str = ""
    protocol_version: str = "1.0"

    # ---- dsh-kit 推送通道（设计见 dsh-ime/doc/SERVER-INTEGRATION.md §8）----
    dsh_mqtt_enabled: bool = True
    # 默认双栈（Linux 上 [::] 同时收 IPv4/IPv6）；某些环境没有 IPv6 栈时 broker 会自动回退 0.0.0.0。
    dsh_mqtt_bind: str = "[::]"  # noqa: S104 - broker 要能被手机连上，默认监听全部网卡
    dsh_mqtt_port: int = 1883
    dsh_mqtt_public_host: str = ""
    dsh_mqtt_tls_cert: str = ""
    dsh_mqtt_tls_key: str = ""
    # §5.1：60 分钟。MQTT 只在 CONNECT 时校验票据，连接存续期间不受影响，
    # 60 分钟足以覆盖常规重连，同时让「冷启动未过期」成为常态（省掉一次 HTTP 续期）。
    dsh_ticket_ttl_min: int = 60
    dsh_msg_ttl_hours: int = 72
    dsh_msg_max_pending: int = 1000
    dsh_push_rate: int = 30
    dsh_clip_rate: int = 60
    dsh_clip_persist: bool = False
    # 设备级凭证：无法持有账号密码的宿主（输入法插件）用它自主续期短票据
    dsh_device_credential_days: int = 30
    dsh_device_refresh_rate: int = 10
    # 服务端提醒：把待办的 remind_at 变成推送（账号体系复用 users/memberships）
    dsh_reminders_enabled: bool = True
    dsh_reminder_level: int = 6
    dsh_reminder_lead_s: int = 0
    dsh_reminder_window_s: int = 3600
    dsh_reminder_interval_s: int = 30

    @property
    def allowed_cors_origins(self) -> list[str]:
        return [item.strip() for item in self.cors_origins.split(",") if item.strip()]

    def validate_for_startup(self) -> None:
        """启动前校验，失败时给出可操作的中文原因。"""
        if len(self.jwt_secret) < 32:
            raise RuntimeError("服务端启动失败：TODO_SERVER_JWT_SECRET 必须是至少 32 字节的随机串")
        if self.max_ops_per_push <= 0:
            raise RuntimeError("服务端启动失败：TODO_SERVER_MAX_OPS_PER_PUSH 必须大于 0")
        if self.snapshot_every_ops < 0:
            raise RuntimeError("服务端启动失败：TODO_SERVER_SNAPSHOT_EVERY_OPS 不能为负数")
        if not 0 <= self.dsh_mqtt_port <= 65535:
            raise RuntimeError("服务端启动失败：TODO_SERVER_DSH_MQTT_PORT 需在 0–65535 之间")
        if bool(self.dsh_mqtt_tls_cert) ^ bool(self.dsh_mqtt_tls_key):
            raise RuntimeError(
                "服务端启动失败：TODO_SERVER_DSH_MQTT_TLS_CERT 与 _KEY 必须同时配置或同时留空"
            )
        if self.dsh_ticket_ttl_min <= 0:
            raise RuntimeError("服务端启动失败：TODO_SERVER_DSH_TICKET_TTL_MIN 必须大于 0")
        if self.dsh_msg_ttl_hours <= 0:
            raise RuntimeError("服务端启动失败：TODO_SERVER_DSH_MSG_TTL_HOURS 必须大于 0")
        if not 1 <= self.dsh_device_credential_days <= 365:
            raise RuntimeError(
                "服务端启动失败：TODO_SERVER_DSH_DEVICE_CREDENTIAL_DAYS 需在 1–365 之间"
            )
