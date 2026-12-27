-- A shop or a site of a company. Its application is signed; the tariff is set by the bank.
CREATE TABLE acquiring.merchants (
    merchant_id UUID PRIMARY KEY DEFAULT uuidv7(),
    client_id UUID NOT NULL,
    created_by UUID NOT NULL,
    terms JSONB NOT NULL,
    state VARCHAR(16) NOT NULL CHECK (state IN ('DRAFT','READY','SUBMITTED','ACTIVE','SUSPENDED','REJECTED','CLOSED','CANCELLED')),
    revision BIGINT NOT NULL CHECK (revision > 0),
    iban VARCHAR(34),
    -- Exact signed bytes; never rebuilt from terms.
    signed_content BYTEA,
    content_hash VARCHAR(64),
    signing JSONB,
    tariff JSONB,
    processing_merchant_id VARCHAR(64) UNIQUE,
    decision_code VARCHAR(64),
    callback_url VARCHAR(500),
    -- AES-256-GCM; signs notifications to the shop.
    callback_secret BYTEA,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (state IN ('DRAFT','CANCELLED') OR (signed_content IS NOT NULL AND content_hash IS NOT NULL AND iban IS NOT NULL)),
    CHECK (state NOT IN ('ACTIVE','SUSPENDED') OR (tariff IS NOT NULL AND processing_merchant_id IS NOT NULL))
);
CREATE INDEX merchants_client ON acquiring.merchants (client_id, merchant_id DESC);
CREATE INDEX merchants_state ON acquiring.merchants (state, merchant_id);

-- The key itself is shown once and never stored.
CREATE TABLE acquiring.merchant_keys (
    key_id UUID PRIMARY KEY DEFAULT uuidv7(),
    merchant_id UUID NOT NULL REFERENCES acquiring.merchants,
    name VARCHAR(100) NOT NULL,
    hash VARCHAR(64) NOT NULL UNIQUE,
    ending VARCHAR(4) NOT NULL,
    created_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ
);
CREATE INDEX merchant_keys_merchant ON acquiring.merchant_keys (merchant_id);

CREATE TABLE acquiring.terminals (
    terminal_id VARCHAR(64) PRIMARY KEY,
    merchant_id UUID NOT NULL REFERENCES acquiring.merchants,
    version BIGINT NOT NULL,
    state VARCHAR(16) NOT NULL CHECK (state IN ('ACTIVE','BLOCKED','REMOVED')),
    model VARCHAR(100) NOT NULL,
    address VARCHAR(255) NOT NULL
);
CREATE INDEX terminals_merchant ON acquiring.terminals (merchant_id);

CREATE TABLE acquiring.payments (
    payment_id UUID PRIMARY KEY DEFAULT uuidv7(),
    merchant_id UUID NOT NULL REFERENCES acquiring.merchants,
    client_id UUID NOT NULL,
    channel VARCHAR(8) NOT NULL CHECK (channel IN ('ONLINE','POS')),
    order_id VARCHAR(64),
    fingerprint VARCHAR(64),
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    currency VARCHAR(3) NOT NULL,
    description VARCHAR(255),
    return_url VARCHAR(500),
    checkout_url VARCHAR(1000),
    processing_payment_id VARCHAR(128) UNIQUE,
    terminal_id VARCHAR(64),
    state VARCHAR(16) NOT NULL CHECK (state IN ('CREATED','PAID','DECLINED','REVERSED','EXPIRED')),
    version BIGINT NOT NULL DEFAULT 0,
    -- Mask, scheme, authorization code, RRN and the 3-D Secure result; never a full card number.
    card JSONB,
    decline_code VARCHAR(64),
    refunded_minor BIGINT NOT NULL DEFAULT 0 CHECK (refunded_minor >= 0),
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ,
    paid_at TIMESTAMPTZ,
    CHECK ((channel = 'ONLINE') = (order_id IS NOT NULL AND fingerprint IS NOT NULL AND expires_at IS NOT NULL)),
    UNIQUE (merchant_id, order_id)
);
CREATE INDEX payments_client ON acquiring.payments (client_id, payment_id DESC);
CREATE INDEX payments_expiring ON acquiring.payments (expires_at) WHERE state IN ('CREATED','DECLINED');

CREATE TABLE acquiring.refunds (
    refund_id UUID PRIMARY KEY DEFAULT uuidv7(),
    payment_id UUID NOT NULL REFERENCES acquiring.payments,
    client_id UUID NOT NULL,
    -- Absent for a refund made at a terminal or by the bank.
    created_by UUID,
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    currency VARCHAR(3) NOT NULL,
    reason VARCHAR(255),
    state VARCHAR(16) NOT NULL CHECK (state IN ('READY','AUTHORIZED','QUEUED','SENDING','IN_BANK','EXECUTED','REJECTED','FAILED','CANCELLED')),
    revision BIGINT NOT NULL CHECK (revision > 0),
    signed_content BYTEA,
    content_hash VARCHAR(64),
    signing JSONB,
    processing_refund_id VARCHAR(128) UNIQUE,
    failure_code VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (created_by IS NULL OR signed_content IS NOT NULL),
    CHECK (state NOT IN ('IN_BANK','EXECUTED') OR processing_refund_id IS NOT NULL)
);
CREATE INDEX refunds_payment ON acquiring.refunds (payment_id);
CREATE INDEX refunds_client ON acquiring.refunds (client_id, refund_id DESC);

-- Verified signatures of an application or a refund, copied from eSign.
CREATE TABLE acquiring.signing_evidence (
    subject_id UUID PRIMARY KEY,
    evidence JSONB NOT NULL
);
CREATE TABLE acquiring.history (
    history_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    subject_id UUID NOT NULL,
    revision BIGINT NOT NULL,
    state VARCHAR(16) NOT NULL,
    action VARCHAR(32) NOT NULL,
    actor VARCHAR(255) NOT NULL,
    code VARCHAR(64),
    occurred_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX history_subject ON acquiring.history (subject_id, history_id);

CREATE TABLE acquiring.settlements (
    settlement_id UUID PRIMARY KEY DEFAULT uuidv7(),
    bank_settlement_id VARCHAR(128) NOT NULL UNIQUE,
    merchant_id UUID NOT NULL REFERENCES acquiring.merchants,
    client_id UUID NOT NULL,
    account_id UUID NOT NULL,
    version BIGINT NOT NULL,
    settlement_date DATE NOT NULL,
    currency VARCHAR(3) NOT NULL,
    gross_minor BIGINT NOT NULL,
    returned_minor BIGINT NOT NULL,
    fee_minor BIGINT NOT NULL,
    withheld_minor BIGINT NOT NULL,
    net_minor BIGINT NOT NULL,
    posting_reference VARCHAR(255),
    -- What does not add up in the bank's own figures; shown, never corrected.
    discrepancies JSONB NOT NULL,
    fingerprint VARCHAR(64) NOT NULL
);
CREATE INDEX settlements_client ON acquiring.settlements (client_id, settlement_date DESC, settlement_id DESC);
CREATE TABLE acquiring.settlement_items (
    settlement_id UUID NOT NULL REFERENCES acquiring.settlements ON DELETE CASCADE,
    position INTEGER NOT NULL,
    type VARCHAR(16) NOT NULL,
    reference VARCHAR(128) NOT NULL,
    amount_minor BIGINT NOT NULL,
    fee_minor BIGINT NOT NULL,
    PRIMARY KEY (settlement_id, position)
);
-- Credits on the accounts shops are settled to, from the bank's account operations.
CREATE TABLE acquiring.postings (
    account_id UUID NOT NULL,
    bank_operation_id VARCHAR(255) NOT NULL,
    client_id UUID NOT NULL,
    amount_minor BIGINT NOT NULL,
    currency VARCHAR(3) NOT NULL,
    booking_date DATE NOT NULL,
    PRIMARY KEY (account_id, bank_operation_id)
);

CREATE TABLE acquiring.request_receipts (
    client_id UUID NOT NULL,
    principal VARCHAR(64) NOT NULL,
    request_key VARCHAR(128) NOT NULL,
    fingerprint VARCHAR(64) NOT NULL,
    subject_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (client_id, principal, request_key)
);

-- Work for background jobs: refunds to the processing and notifications to shops.
CREATE TABLE acquiring.tasks (
    task_id UUID PRIMARY KEY DEFAULT uuidv7(),
    kind VARCHAR(8) NOT NULL CHECK (kind IN ('REFUND','NOTIFY')),
    subject_id UUID NOT NULL,
    payload TEXT,
    state VARCHAR(8) NOT NULL CHECK (state IN ('PENDING','LEASED','DONE','DEAD')),
    attempts INTEGER NOT NULL DEFAULT 0,
    available_at TIMESTAMPTZ NOT NULL,
    lease_token UUID,
    lease_until TIMESTAMPTZ,
    CHECK ((state = 'LEASED') = (lease_token IS NOT NULL AND lease_until IS NOT NULL))
);
CREATE INDEX tasks_due ON acquiring.tasks (kind, available_at) WHERE state IN ('PENDING','LEASED');
CREATE INDEX tasks_subject ON acquiring.tasks (subject_id);

-- Read and written by ua.obs.messaging.AuditOutboxStore.
CREATE TABLE acquiring.audit_outbox (
    sequence BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id UUID NOT NULL UNIQUE,
    partition_key VARCHAR(200) NOT NULL,
    payload TEXT NOT NULL CHECK (octet_length(payload) <= 65536),
    state VARCHAR(12) NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING','LEASED','PUBLISHED')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    available_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    lease_owner UUID,
    lease_until TIMESTAMPTZ,
    published_at TIMESTAMPTZ,
    CHECK ((state = 'LEASED') = (lease_owner IS NOT NULL AND lease_until IS NOT NULL)),
    CHECK ((state = 'PUBLISHED') = (published_at IS NOT NULL))
);
CREATE INDEX audit_outbox_due ON acquiring.audit_outbox (available_at,sequence) WHERE state <> 'PUBLISHED';
CREATE INDEX audit_outbox_key ON acquiring.audit_outbox (partition_key,sequence) WHERE state <> 'PUBLISHED';
