-- ============================================================
-- V6 冷数据归档表 messages_archive
--
-- 在线聊天记录会持续增长；当 messages 表行数达到阈值时，
-- 归档任务把「已读且较早」的消息整段搬入本表并从主表删除，
-- 保持主表体积可控、历史查询索引深度稳定。
-- 按 msg_id 做 RANGE 分区，归档写入天然落在对应分区。
-- ============================================================

CREATE TABLE IF NOT EXISTS messages_archive (
    msg_id        BIGINT       NOT NULL COMMENT '消息 ID（沿用 messages 原值，主键）',
    from_id       VARCHAR(20)  COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '发送者 QQ 号',
    to_id         VARCHAR(20)  COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '接收者 QQ 号或群号',
    content       TEXT         COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '消息正文',
    client_msg_id VARCHAR(64)  COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '客户端消息 ID（跨表去重靠应用层预检）',
    msg_type      VARCHAR(32)  COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PRIVATE_CHAT' COMMENT '消息类型',
    send_time     DATETIME     NOT NULL COMMENT '发送时间',
    is_read       TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '是否已读',
    PRIMARY KEY (msg_id),
    KEY idx_arch_history (from_id, to_id, msg_id),
    KEY idx_arch_receiver (to_id, msg_id),
    KEY idx_arch_from (from_id, msg_id),
    KEY idx_arch_client (client_msg_id),
    KEY idx_arch_time (send_time)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '聊天记录冷数据归档表（按 msg_id 分段分区，由归档任务维护）'
PARTITION BY RANGE (msg_id) (
    PARTITION p0 VALUES LESS THAN (1000000) ENGINE = InnoDB,
    PARTITION p1 VALUES LESS THAN (2000000) ENGINE = InnoDB,
    PARTITION p2 VALUES LESS THAN (3000000) ENGINE = InnoDB,
    PARTITION p3 VALUES LESS THAN (4000000) ENGINE = InnoDB,
    PARTITION p4 VALUES LESS THAN (5000000) ENGINE = InnoDB,
    PARTITION p5 VALUES LESS THAN (6000000) ENGINE = InnoDB,
    PARTITION p6 VALUES LESS THAN (7000000) ENGINE = InnoDB,
    PARTITION p7 VALUES LESS THAN (8000000) ENGINE = InnoDB,
    PARTITION p8 VALUES LESS THAN (9000000) ENGINE = InnoDB,
    PARTITION p9 VALUES LESS THAN (10000000) ENGINE = InnoDB,
    PARTITION p_max VALUES LESS THAN MAXVALUE ENGINE = InnoDB
);
