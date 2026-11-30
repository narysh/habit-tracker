ALTER TABLE pending_mcp_deletes
  ADD COLUMN action_type TEXT NOT NULL DEFAULT 'DELETE' CHECK (action_type IN ('DELETE','UPDATE')),
  ADD COLUMN original_content JSONB,
  ADD COLUMN proposed_content JSONB;
