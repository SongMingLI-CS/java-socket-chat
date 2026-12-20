-- Each successful membership operation has one immutable, actor-scoped receipt.
-- The per-group maximum change_id serves as the roster revision. No message bodies here.
CREATE TABLE IF NOT EXISTS group_changes (
    change_id BIGINT NOT NULL AUTO_INCREMENT,
    group_id BIGINT NOT NULL,
    actor_id VARCHAR(20) NOT NULL,
    request_key VARBINARY(256) NOT NULL,
    action VARCHAR(12) NOT NULL,
    target_id VARCHAR(20) NOT NULL,
    prior_revision BIGINT NOT NULL,
    boundary_id BIGINT NOT NULL,
    changed_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY(change_id),
    UNIQUE KEY uk_change_request(actor_id,request_key),
    KEY idx_change_revision(group_id,change_id),
    KEY idx_change_target(group_id,target_id,change_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
