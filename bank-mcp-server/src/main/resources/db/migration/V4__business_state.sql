-- Tool result snapshots — bank-mcp-server stores the tool output (list_payees, list_accounts, etc.)
-- each time Agent reads data that might later be used for referential resolution. The snapshot
-- includes enough detail to verify that a subsequent write request targets the correct entity
-- even when the user referred to it by index ("first payee", "savings account") or by other
-- reference rather than by canonical name.
CREATE TABLE IF NOT EXISTS tool_snapshot (
    id              uuid primary key default gen_random_uuid(),
    customer_id     uuid not null,
    session_id      text not null,
    tool_name       text not null,                    -- list_payees, list_accounts, list_cards
    result_json     jsonb not null,                   -- full tool result payload
    entity_key      text,                             -- entity kind: 'payee', 'account', 'card'
    entity_ids      uuid[] default '{}',              -- ordered list of entity ids in result
    entity_names    text[] default '{}',              -- ordered list of entity display names
    created_at      timestamptz not null default now()
);

CREATE INDEX IF NOT EXISTS ts_customer_session
    ON tool_snapshot (customer_id, session_id, tool_name, created_at desc);

-- Structured business state — managed by agent-service via bank-mcp-server /internal/ endpoints.
-- One row per (customer, session) tracks the current business intent and its parameters,
-- decoupled from ChatMemory natural language history. Version increments on every parameter
-- change so that a concurrent confirm of an old PENDING is rejected by the newer state.
CREATE TABLE IF NOT EXISTS business_state (
    id                      uuid primary key default gen_random_uuid(),
    customer_id             uuid not null,
    session_id              text not null,
    intent                  text,                      -- 'TRANSFER', 'FREEZE_CARD', 'DISPUTE', null=draft
    from_account_id         uuid,
    payee_id                uuid,
    amount                  numeric(14,2),
    card_id                 uuid,
    transaction_id          uuid,
    payee_index             integer,                   -- 0-based index in the snapshot
    payee_snapshot_id       uuid references tool_snapshot(id),
    referent_text           text,                      -- user's original referent: '第一个收款人'
    status                  text not null default 'DRAFT',
    version                 integer not null default 1,
    pending_action_id       uuid references pending_action(id),
    created_at              timestamptz not null default now(),
    updated_at              timestamptz not null default now(),
    unique (customer_id, session_id)
);

CREATE INDEX IF NOT EXISTS bs_customer_session
    ON business_state (customer_id, session_id);
