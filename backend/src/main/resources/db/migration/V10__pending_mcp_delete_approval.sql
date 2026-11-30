CREATE TABLE pending_mcp_deletes (
  id UUID PRIMARY KEY,
  user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  item_id UUID NOT NULL,
  expected_version BIGINT NOT NULL CHECK (expected_version > 0),
  operation_id UUID NOT NULL,
  item_title TEXT NOT NULL,
  item_type TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','APPROVED','REJECTED','EXPIRED','STALE')),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  expires_at TIMESTAMPTZ NOT NULL,
  UNIQUE(user_id, operation_id)
);
CREATE INDEX pending_mcp_deletes_user_status ON pending_mcp_deletes(user_id, status, created_at);
