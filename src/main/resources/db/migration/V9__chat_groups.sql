-- ============================================================
-- V9 群聊表 chat_groups / group_members
--
-- 协议中早已定义 MessageType.GROUP_CHAT，但改造前既没有建表也没有处理器，
-- 属于「有 UI 概念、无后端链路」的典型未完成功能。此处补上数据模型。
-- ============================================================

CREATE TABLE IF NOT EXISTS chat_groups (
    group_id   BIGINT       NOT NULL AUTO_INCREMENT COMMENT '群号（主键）',
    name       VARCHAR(50)  COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '群名称',
    owner_id   VARCHAR(20)  COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '群主 QQ 号',
    created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (group_id),
    KEY idx_owner (owner_id),
    CONSTRAINT fk_group_owner FOREIGN KEY (owner_id) REFERENCES users (qq_id)
        ON DELETE CASCADE ON UPDATE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '群聊表';

CREATE TABLE IF NOT EXISTS group_members (
    group_id  BIGINT       NOT NULL COMMENT '群号',
    qq_id     VARCHAR(20)  COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '成员 QQ 号',
    joined_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '入群时间',
    PRIMARY KEY (group_id, qq_id),
    KEY idx_gm_user (qq_id),
    CONSTRAINT fk_gm_group FOREIGN KEY (group_id) REFERENCES chat_groups (group_id)
        ON DELETE CASCADE ON UPDATE CASCADE,
    CONSTRAINT fk_gm_user FOREIGN KEY (qq_id) REFERENCES users (qq_id)
        ON DELETE CASCADE ON UPDATE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '群成员表';
