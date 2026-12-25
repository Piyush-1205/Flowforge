-- Transactional outbox (ADR-003). A row is written in the same transaction that dispatches a task, and published to
-- Kafka afterwards, so a dispatch is never committed without its message or sent without its commit.
CREATE TABLE outbox_events (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    topic        varchar(200) NOT NULL,
    message_key  varchar(200) NOT NULL,
    payload      jsonb        NOT NULL,
    created_at   timestamptz  NOT NULL DEFAULT now(),
    published_at timestamptz
);

CREATE INDEX outbox_events_unpublished_idx ON outbox_events (id) WHERE published_at IS NULL;

-- Incremented on every dispatch; a claim must present the current value, so a hint from an earlier dispatch is stale.
-- Tasks already DISPATCHED at upgrade have no outbox row; their claim deadline lapses and the sweeper re-dispatches them.
ALTER TABLE task_executions ADD COLUMN dispatch_generation bigint NOT NULL DEFAULT 0;
