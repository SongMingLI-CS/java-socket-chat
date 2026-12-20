-- Existing memberships retain their previously accessible history.
-- A later invitation always gets a new membership_id, even when no message intervenes.
ALTER TABLE group_members
    ADD COLUMN visible_after_msg_id BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN membership_id BIGINT NOT NULL DEFAULT 0;
