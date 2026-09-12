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
