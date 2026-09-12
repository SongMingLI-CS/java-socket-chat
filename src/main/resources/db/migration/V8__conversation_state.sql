-- ============================================================
-- V8 会话个性化状态表 conv_state
--
-- 「会话列表」本身由 messages 聚合而来（每个对端取最后一条消息），
-- 但置顶、删除会话属于<b>用户私有视图</b>，不能写进消息表，
-- 因此单独建表存放 (user_id, peer_id) 维度的标记位。
-- ============================================================

CREATE TABLE IF NOT EXISTS conv_state (
    user_id    VARCHAR(20) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '用户 QQ 号（会话主人）',
    peer_id    VARCHAR(20) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '对方账号或群号',
    pinned     TINYINT(1)  NOT NULL DEFAULT 0 COMMENT '是否置顶：0否 1是',
    hidden     TINYINT(1)  NOT NULL DEFAULT 0 COMMENT '是否隐藏（删除会话）：0否 1是',
    updated_at DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (user_id, peer_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '会话个性化状态表';
