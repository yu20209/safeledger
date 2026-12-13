-- R1: Execution result unknown — add the UNKNOWN status that PendingActionService.confirm()
-- writes when the bank call threw a RuntimeException (network interruption, socket reset, etc).
-- Also adds retry accounting so automated recovery can bound its attempts.
ALTER TABLE pending_action ADD COLUMN IF NOT EXISTS retry_count integer NOT NULL DEFAULT 0;
ALTER TABLE pending_action ADD COLUMN IF NOT EXISTS last_unknown_reason text;

-- Status values are a varchar enum in Java, not a DB enum, so we do not need to add UNKNOWN
-- to any database type. The old 7 values (PENDING/CONFIRMED/EXECUTED/FAILED/EXPIRED/CANCELLED/SUPERSEDED)
-- plus the new UNKNOWN and REVIEW_REQUIRED are all free-form strings stored in the status column.
-- REVIEW_REQUIRED is used when automated recovery exhausts its retry budget; a human must reconcile
-- against the bank's authoritative ledger.
