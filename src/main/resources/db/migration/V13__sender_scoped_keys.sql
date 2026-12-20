-- A maintenance window is required. Do not run pre-1.4 writers after this change.
ALTER TABLE messages DROP INDEX uk_client_msg,
    ADD KEY idx_message_lookup (from_id,client_msg_id),
    ADD KEY idx_kind_peer (msg_type,to_id,msg_id);
