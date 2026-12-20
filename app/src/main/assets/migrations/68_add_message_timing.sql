-- 助手消息记录首字延迟与本次调用总耗时，供 UI 计算 token 吞吐（输出 tokens ÷ 纯生成时间）。
-- 两列均可空：旧数据与未走流式计时的调用保持 NULL，UI 据此不显示吞吐。
ALTER TABLE agent_messages ADD COLUMN ttfbMillis INTEGER;
ALTER TABLE agent_messages ADD COLUMN durationMillis INTEGER;
