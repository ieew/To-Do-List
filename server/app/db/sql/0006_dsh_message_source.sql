-- §4.6 审计：消息来源只记元数据，不记内容。
-- api：登录用户经 POST /v1/dsh/push 发起；reminder：服务端提醒扫描生成；
-- internal：系统内部（清理、回填等）生成。
ALTER TABLE dsh_messages ADD COLUMN source_kind TEXT NOT NULL DEFAULT 'api';
ALTER TABLE dsh_messages ADD COLUMN source_ref TEXT;
