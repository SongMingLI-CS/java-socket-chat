-- Serialise message allocation per conversation. IDs are allowed to have gaps.
CREATE TABLE IF NOT EXISTS conversation_guard (
    conversation_key VARBINARY(64) NOT NULL PRIMARY KEY
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS message_request (
    from_id VARCHAR(20) NOT NULL,
    client_key VARBINARY(256) NOT NULL,
    msg_id BIGINT NOT NULL UNIQUE,
    msg_type VARCHAR(32) NOT NULL,
    to_id VARCHAR(20) NOT NULL,
    saved_at DATETIME NOT NULL,
    format_version SMALLINT NOT NULL DEFAULT 1,
    PRIMARY KEY(from_id,client_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Duplicate keys referring to distinct messages must stop migration, never pick a winner.
INSERT INTO message_request(from_id,client_key,msg_id,msg_type,to_id,saved_at,format_version)
SELECT from_id,CAST(client_msg_id AS BINARY),msg_id,msg_type,to_id,send_time,0
FROM messages WHERE client_msg_id IS NOT NULL
UNION ALL
SELECT from_id,CAST(client_msg_id AS BINARY),msg_id,msg_type,to_id,send_time,0
FROM messages_archive WHERE client_msg_id IS NOT NULL;
