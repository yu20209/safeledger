-- Task 1.2: bounded, backoff-based recovery scheduling. The previous recover loop could scan
-- every UNKNOWN/CONFIRMED row each sweep (limit applied after the loop, not at the DB), and had
-- no concept of "wait N seconds before trying again". This migration adds:
--   next_retry_at   — earliest timestamp this row can be reconciled again (exponential backoff)
--   recovery_claim  — short-lived lease token so two instances cannot reconcile the same row
--   recovery_claim_expires_at  — when the above lease expires
-- CONFIRMED rows get a retry ceiling too; if they still cannot be reconciled after 5 attempts
-- (with exponential backoff) they flip to REVIEW_REQUIRED for operator attention — never
-- silently stay CONFIRMED forever.
ALTER TABLE pending_action ADD COLUMN IF NOT EXISTS next_retry_at TIMESTAMPTZ;
ALTER TABLE pending_action ADD COLUMN IF NOT EXISTS recovery_claim UUID;
ALTER TABLE pending_action ADD COLUMN IF NOT EXISTS recovery_claim_expires_at TIMESTAMPTZ;

-- Index the scheduler query — without it the sweep would seq-scan pending_action every 30s.
CREATE INDEX IF NOT EXISTS pending_action_recovery_idx
    ON pending_action (next_retry_at)
    WHERE status IN ('UNKNOWN', 'CONFIRMED');
