-- ============================================================
-- V5 聊天记录主表 messages
--
-- 这是「真实数据驱动」的关键表：改造前私聊消息在接收者在线时只在内存中转发，
-- 刷新页面即永久丢失。messages 表让每条消息落库，从而支持：
--   * 会话历史分页拉取（按 from_id + to_id + msg_id 走 idx_history）
--   * 未读计数与已读回执（idx_read / idx_unread_lookup）
--   * 客户端幂等重发去重（client_msg_id 唯一键）
-- ============================================================

CREATE TABLE IF NOT EXISTS messages (
    msg_id        BIGINT       NOT NULL AUTO_INCREMENT COMMENT '消息 ID，主键',
    from_id       VARCHAR(20)  COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '发送者 QQ 号',
    to_id         VARCHAR(20)  COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '接收者 QQ 号',
    content       TEXT         COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '消息正文',
    client_msg_id VARCHAR(64)  COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '客户端消息 ID（幂等去重）',
    msg_type      VARCHAR(32)  COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PRIVATE_CHAT' COMMENT '消息类型',
    send_time     DATETIME     NOT NULL COMMENT '发送时间',
    is_read       TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '已读标记：0未读 1已读',
    PRIMARY KEY (msg_id),
    UNIQUE KEY uk_client_msg (client_msg_id),
    KEY idx_history (from_id, to_id, msg_id),
    KEY idx_receiver (to_id, msg_id),
    KEY idx_read (to_id, from_id, is_read),
    KEY idx_msg_from (from_id),
    KEY idx_msg_to (to_id),
    KEY idx_from_msg (from_id, msg_id),
    KEY idx_unread_lookup (to_id, is_read, from_id),
    KEY idx_archiver_candidate (is_read, msg_type, send_time, msg_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '聊天记录表';
