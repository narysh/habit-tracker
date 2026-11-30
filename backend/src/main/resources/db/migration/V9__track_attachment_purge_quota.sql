-- Retain attachment ownership and byte size while object deletion is pending.
-- Legacy rows remain nullable/zero until their next successful purge because their metadata
-- was discarded by V5 before this migration was introduced.
ALTER TABLE account_file_purge ADD COLUMN user_id UUID;
ALTER TABLE account_file_purge ADD COLUMN size_bytes BIGINT NOT NULL DEFAULT 0 CHECK (size_bytes >= 0);
CREATE INDEX account_file_purge_user ON account_file_purge(user_id);
