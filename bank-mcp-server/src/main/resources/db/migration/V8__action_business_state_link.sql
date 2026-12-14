-- Task 2 (BusinessState ↔ PendingAction atomic closure):
-- Record on the action which BusinessState row owns it, and at which version. This lets Confirm
-- verify that the state still points at THIS action (and at the same version) instead of trusting
-- the session's "latest" state, which a newer request may have already redirected.
--
-- Both columns are nullable on purpose: actions created through internal/test paths (no business
-- state) keep NULL and confirm() falls back to the previous session-scoped check for them.
ALTER TABLE pending_action ADD COLUMN IF NOT EXISTS business_state_id UUID;
ALTER TABLE pending_action ADD COLUMN IF NOT EXISTS business_state_version INTEGER;

CREATE INDEX IF NOT EXISTS pending_action_business_state_idx
    ON pending_action (business_state_id);
