-- Email Delivery System: database schema.
-- Docker Compose runs this file once, the first time the database volume is created.

-- One row per email the client asked us to send. Shared by all its recipients.
CREATE TABLE messages (
    id         uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    sender     text        NOT NULL CHECK (length(sender) BETWEEN 3 AND 254),
    subject    text        NOT NULL CHECK (length(subject) BETWEEN 1 AND 200),
    body       text        NOT NULL CHECK (length(body) BETWEEN 1 AND 100000),
    created_at timestamptz NOT NULL DEFAULT now()
);

-- One row per (message, recipient). This is the real unit of delivery:
-- one recipient can bounce while another succeeds, so each needs its own status.
CREATE TABLE deliveries (
    id              bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    message_id      uuid        NOT NULL REFERENCES messages (id),
    -- The CHECK makes sure nobody can store "Bob@X.com" next to "bob@x.com".
    -- The suppression lookup depends on every address being lower-case.
    recipient       text        NOT NULL CHECK (recipient = lower(recipient)),
    status          text        NOT NULL CHECK (status IN ('QUEUED', 'SENT', 'FAILED', 'SUPPRESSED')),
    attempts        integer     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    -- The worker only picks rows whose time has come. Retries and delayed sends both use this.
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    detail          text,       -- last error, or the reason a delivery was suppressed
    sent_at         timestamptz,
    updated_at      timestamptz NOT NULL DEFAULT now(),
    -- Same address listed twice in one message must not produce two emails.
    UNIQUE (message_id, recipient)
);

-- The worker's question is always "which QUEUED rows are due, oldest first?".
-- A partial index keeps it tiny: SENT/FAILED rows (the vast majority over time) are not in it.
CREATE INDEX deliveries_due_idx ON deliveries (next_attempt_at, id) WHERE status = 'QUEUED';

-- Every bounce or complaint we are told about. This is both the audit log
-- and the duplicate filter: event_id is the primary key, so replaying the same event does nothing.
CREATE TABLE bounce_events (
    event_id    text        PRIMARY KEY CHECK (length(event_id) BETWEEN 1 AND 100),
    email       text        NOT NULL CHECK (email = lower(email)),
    type        text        NOT NULL CHECK (type IN ('HARD_BOUNCE', 'SOFT_BOUNCE', 'COMPLAINT')),
    detail      text,
    received_at timestamptz NOT NULL DEFAULT now()
);

-- Supports "how many soft bounces did this address have in the last 7 days?".
CREATE INDEX bounce_events_email_time_idx ON bounce_events (email, received_at);

-- THE UNIQUE FEATURE: addresses we must never send to again.
-- If a row exists, the address is suppressed. The primary key makes "suppress twice" harmless.
CREATE TABLE suppressions (
    email              text        PRIMARY KEY CHECK (email = lower(email)),
    reason             text        NOT NULL CHECK (reason IN ('HARD_BOUNCE', 'COMPLAINT', 'SOFT_BOUNCE_LIMIT')),
    caused_by_event_id text        NOT NULL REFERENCES bounce_events (event_id),
    created_at         timestamptz NOT NULL DEFAULT now()
);
