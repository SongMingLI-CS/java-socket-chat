-- ============================================================
-- V1 基线：用户、好友关系、离线消息
--
-- 对应「迁移器引入前已存在的库结构快照」。脚本全部使用
-- CREATE TABLE IF NOT EXISTS，可安全重复执行；在已经存在这些表的老库上
-- 本脚本不会产生任何变更。
-- ============================================================

CREATE TABLE IF NOT EXISTS users (
    qq_id        VARCHAR(20)  COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'QQ号，主键',
    nickname     VARCHAR(50)  COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '昵称',
    password     VARCHAR(100) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '登录密码（加密/哈希后存储，勿存明文）',
    avatar_url   VARCHAR(255) COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '头像 URL',
    signature    VARCHAR(255) COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '个性签名',
    status       TINYINT      NOT NULL DEFAULT 0 COMMENT '在线状态：0离线 1在线 2隐身 3忙碌',
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '注册时间',
    PRIMARY KEY (qq_id),
    KEY idx_nickname (nickname)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '用户表';

CREATE TABLE IF NOT EXISTS friends (
    id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    user_id     VARCHAR(20)  COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '用户 QQ 号',
    friend_id   VARCHAR(20)  COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '好友 QQ 号',
    remark      VARCHAR(50)  COLLATE utf8mb4_unicode_ci DEFAULT NULL COMMENT '好友备注',
    created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '添加时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_friend (user_id, friend_id),
    KEY idx_friend_id (friend_id),
    CONSTRAINT fk_friends_user FOREIGN KEY (user_id) REFERENCES users (qq_id)
        ON DELETE CASCADE ON UPDATE CASCADE,
    CONSTRAINT fk_friends_friend FOREIGN KEY (friend_id) REFERENCES users (qq_id)
        ON DELETE CASCADE ON UPDATE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '好友关系表';

CREATE TABLE IF NOT EXISTS offline_messages (
    msg_id      BIGINT       NOT NULL AUTO_INCREMENT COMMENT '消息 ID，主键',
    sender_id   VARCHAR(20)  COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '发送者 QQ 号',
    receiver_id VARCHAR(20)  COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '接收者 QQ 号',
    msg_type    VARCHAR(32)  COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '消息类型（对应 MessageType 枚举名，如 PRIVATE_CHAT）',
    content     TEXT         COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '消息正文（可存 JSON 字符串以支持富文本）',
    send_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '发送时间',
    is_read     TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '是否已读：0未读 1已读',
    PRIMARY KEY (msg_id),
    KEY idx_sender_id (sender_id),
    KEY idx_receiver_read_time (receiver_id, is_read, send_time),
    CONSTRAINT fk_offmsg_sender FOREIGN KEY (sender_id) REFERENCES users (qq_id)
        ON DELETE CASCADE ON UPDATE CASCADE,
    CONSTRAINT fk_offmsg_receiver FOREIGN KEY (receiver_id) REFERENCES users (qq_id)
        ON DELETE CASCADE ON UPDATE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '离线消息表';
