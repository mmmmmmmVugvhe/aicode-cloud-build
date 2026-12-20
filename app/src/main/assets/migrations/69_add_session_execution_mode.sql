-- 会话级执行方式：WORKSPACE / SANDBOX，旧会话默认真实工作区。
ALTER TABLE chat_sessions ADD COLUMN executionMode TEXT NOT NULL DEFAULT 'WORKSPACE';
