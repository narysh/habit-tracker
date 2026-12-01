-- Keep compact approval tombstones so operation_id retries remain recognizable,
-- but make retained user content eligible for bounded background scrubbing.
CREATE INDEX pending_mcp_payload_cleanup
  ON pending_mcp_deletes(created_at,id)
  WHERE original_content IS NOT NULL OR proposed_content IS NOT NULL;
