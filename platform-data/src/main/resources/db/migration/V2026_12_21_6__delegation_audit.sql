ALTER TABLE platform_audit_log
  ADD COLUMN view_type VARCHAR(16) NULL,
  ADD COLUMN access_mode VARCHAR(32) NULL,
  ADD COLUMN execution_identity VARCHAR(128) NULL,
  ADD COLUMN request_id VARCHAR(36) NULL,
  ADD COLUMN execution_id VARCHAR(64) NULL,
  ADD INDEX idx_audit_execution (execution_id, occurred_at),
  ADD INDEX idx_audit_request (request_id);
