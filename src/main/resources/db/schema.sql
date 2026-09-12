-- ============================================================
-- 仿 QQ 即时通讯系统 —— 完整结构脚本（全量初始化）
--
-- 【重要】本文件由 src/main/resources/db/migration/ 下的迁移脚本自动拼装生成，
-- 是「全新安装」时的全量 DDL；日常结构变更请勿直接改本文件，
-- 而应新增 V<n>__xxx.sql 迁移脚本，然后重新生成本文件。
--
-- 应用启动时会自动执行迁移（无需手工执行本脚本）：
--   java -jar target/java-socket-chat-jar-with-dependencies.jar
-- 若需人工建库，可执行本脚本或按序执行各迁移脚本；
-- 所有语句均为幂等形式（CREATE TABLE IF NOT EXISTS），可重复执行。
-- ============================================================

CREATE DATABASE IF NOT EXISTS chat_system
    DEFAULT CHARACTER SET utf8mb4
    COLLATE utf8mb4_unicode_ci;

USE chat_system;
-- ############################################################
-- 来源: db/migration/V1__baseline.sql
-- ############################################################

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


-- ############################################################
-- 来源: db/migration/V5__chat_messages.sql
-- ############################################################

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


-- ############################################################
-- 来源: db/migration/V6__message_archive.sql
-- ############################################################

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


-- ############################################################
-- 来源: db/migration/V7__friend_requests.sql
-- ############################################################

-- ============================================================
-- V7 好友申请表 friend_requests
--
-- 改造前「加好友」是单向立即生效（addFriendship 直接双向插入），
-- 没有任何确认环节——这在真实 IM 中既不符合产品语义，也意味着
-- 任何人都能强行把自己塞进别人的好友列表（越权写入）。
-- 引入申请表后流程变为：
--   申请人 -> 写入 status=0 -> 对方同意(status=1，建立双向好友关系)
--                               或拒绝(status=2，仅留痕)
-- ============================================================

CREATE TABLE IF NOT EXISTS friend_requests (
    id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '申请 ID，主键',
    from_id    VARCHAR(20)  COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '申请人 QQ 号',
    to_id      VARCHAR(20)  COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '接收人 QQ 号',
    status     TINYINT      NOT NULL DEFAULT 0 COMMENT '0待处理 1已同意 2已拒绝',
    created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '申请时间',
    updated_at DATETIME     DEFAULT NULL COMMENT '处理时间',
    PRIMARY KEY (id),
    KEY idx_req_to (to_id, status),
    KEY idx_req_from (from_id, status),
    CONSTRAINT fk_req_from FOREIGN KEY (from_id) REFERENCES users (qq_id)
        ON DELETE CASCADE ON UPDATE CASCADE,
    CONSTRAINT fk_req_to FOREIGN KEY (to_id) REFERENCES users (qq_id)
        ON DELETE CASCADE ON UPDATE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '好友申请表';


-- ############################################################
-- 来源: db/migration/V8__conversation_state.sql
-- ############################################################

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


-- ############################################################
-- 来源: db/migration/V9__chat_groups.sql
-- ############################################################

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


-- ############################################################
-- 来源: db/migration/V10__user_tokens.sql
-- ############################################################

-- ============================================================
-- V10 登录令牌表 user_tokens
--
-- 用于「记住我 / 免密重连」：登录成功后下发 token，写入本表并记录
-- 过期时间；客户端重连时用 token 直接换会话，避免在本地长期保存口令。
-- 采用滑动续期：每次校验通过都把 expire_at 往后推。
-- ============================================================

CREATE TABLE IF NOT EXISTS user_tokens (
    token     VARCHAR(64) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '令牌（主键）',
    qq_id     VARCHAR(20) COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '所属用户',
    expire_at DATETIME    NOT NULL COMMENT '过期时间（滑动续期）',
    PRIMARY KEY (token),
    KEY idx_ut_user (qq_id),
    CONSTRAINT fk_ut_user FOREIGN KEY (qq_id) REFERENCES users (qq_id)
        ON DELETE CASCADE ON UPDATE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '登录令牌表';


