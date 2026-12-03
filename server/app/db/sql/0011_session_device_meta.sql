-- 登录会话的可读设备信息：登录/注册时由客户端上报，用于在 Web 面板里
-- 和推送设备一样显示「设备名 + 设备 id + 平台」，而不是只显示一串随机 id。

ALTER TABLE refresh_tokens ADD COLUMN device_name TEXT;
ALTER TABLE refresh_tokens ADD COLUMN platform TEXT;
