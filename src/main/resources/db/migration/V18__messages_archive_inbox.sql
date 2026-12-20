-- Keep the message body out of inbox aggregates. Check disk headroom before upgrading.
-- One atomic DDL per table, independently resumable after an interrupted version insert.
ALTER TABLE messages_archive
    ADD INDEX idx_inbox (msg_type,to_id,is_read,from_id,msg_id),
    ADD INDEX idx_outbox (msg_type,from_id,to_id,msg_id);
