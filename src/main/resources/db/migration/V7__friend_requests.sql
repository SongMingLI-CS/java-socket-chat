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
