-- Legacy bearer values are never accepted by the new code. Retire the old table separately.
CREATE TABLE IF NOT EXISTS login_sessions (
    digest BINARY(32) NOT NULL PRIMARY KEY,
    qq_id VARCHAR(20) NOT NULL,
    expire_at DATETIME(3) NOT NULL,
    KEY idx_login_expire(expire_at),
    CONSTRAINT fk_login_user FOREIGN KEY (qq_id) REFERENCES users(qq_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS conversation_pref (
    user_id VARCHAR(20) NOT NULL,
    is_group BOOLEAN NOT NULL,
    peer_id VARCHAR(20) NOT NULL,
    pinned BOOLEAN NOT NULL DEFAULT FALSE,
    hidden BOOLEAN NOT NULL DEFAULT FALSE,
    muted BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY(user_id,is_group,peer_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Preserve ambiguous old choices in conv_state. Both previews stay hidden until explicitly restored.
INSERT INTO conversation_pref(user_id,is_group,peer_id,pinned,hidden)
SELECT c.user_id,0,u.qq_id,IF(g.qq_id IS NULL,c.pinned,0),c.hidden
FROM conv_state c JOIN users u ON u.qq_id=c.peer_id
LEFT JOIN group_members g ON CAST(g.group_id AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_unicode_ci=c.peer_id AND g.qq_id=c.user_id
ON DUPLICATE KEY UPDATE pinned=conversation_pref.pinned;
INSERT INTO conversation_pref(user_id,is_group,peer_id,pinned,hidden)
SELECT c.user_id,1,c.peer_id,IF(u.qq_id IS NULL,c.pinned,0),c.hidden
FROM conv_state c JOIN group_members g ON CAST(g.group_id AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_unicode_ci=c.peer_id AND g.qq_id=c.user_id
LEFT JOIN users u ON u.qq_id=c.peer_id
ON DUPLICATE KEY UPDATE pinned=conversation_pref.pinned;

CREATE TABLE IF NOT EXISTS group_read (
    group_id BIGINT NOT NULL,
    qq_id VARCHAR(20) NOT NULL,
    last_msg_id BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY(group_id,qq_id),
    CONSTRAINT fk_read_member FOREIGN KEY (group_id,qq_id) REFERENCES group_members(group_id,qq_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS group_creation (
    owner_id VARCHAR(20) NOT NULL,
    request_key VARBINARY(256) NOT NULL,
    group_id BIGINT NOT NULL UNIQUE,
    request_name VARCHAR(50) NOT NULL,
    invited TEXT NOT NULL,
    PRIMARY KEY(owner_id,request_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
