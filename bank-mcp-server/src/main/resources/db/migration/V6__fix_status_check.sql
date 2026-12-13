-- Fix the CHECK constraint to allow the two new states introduced by the UNKNOWN execution
-- handling (H12). Without this, PendingActionService.confirm() cannot persist a RuntimeException
-- outcome — PostgreSQL rejects the UPDATE with a constraint violation, making the whole UNKNOWN
-- recovery design dead code. Also adds an updated_at column so recoverUnknownActions ordering
-- and the retry loop can track "how long has this action been in its current state".
ALTER TABLE pending_action DROP CONSTRAINT IF EXISTS pending_action_status_check;
ALTER TABLE pending_action ADD CONSTRAINT pending_action_status_check
    CHECK (status IN (
        'PENDING',
        'CONFIRMED',
        'EXECUTED',
        'FAILED',
        'EXPIRED',
        'CANCELLED',
        'SUPERSEDED',
        'UNKNOWN',
        'REVIEW_REQUIRED'
    ));

-- updated_at was referenced by V5 retry logic but never declared. Default to created_at so
-- existing rows get a value; a trigger would be nicer but out of scope for this migration.
ALTER TABLE pending_action ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ;
UPDATE pending_action SET updated_at = COALESCE(updated_at, confirmed_at, executed_at, created_at);
