-- 已有库执行一次。消息序号从 0 开始，NULL 表示还没有摘要。
ALTER TABLE ai_conversation
    ADD COLUMN summary TEXT DEFAULT NULL COMMENT '窗口外的历史对话摘要',
    ADD COLUMN summary_seq INT DEFAULT NULL COMMENT '已纳入摘要的最后一条消息序号（含）';
