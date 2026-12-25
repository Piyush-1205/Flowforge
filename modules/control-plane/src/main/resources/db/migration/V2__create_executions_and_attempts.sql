CREATE TABLE workflow_executions (
    id               UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    workflow_name    VARCHAR(100) NOT NULL,
    workflow_version INTEGER      NOT NULL,
    status           VARCHAR(20)  NOT NULL,
    caller_id        VARCHAR(100) NOT NULL,
    idempotency_key  VARCHAR(200) NOT NULL,
    input_hash       CHAR(64)     NOT NULL,
    input_json       JSONB        NOT NULL,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT fk_workflow_executions_definition
        FOREIGN KEY (workflow_name, workflow_version) REFERENCES workflow_definitions (name, version),
    CONSTRAINT uq_workflow_executions_idempotency UNIQUE (caller_id, workflow_name, idempotency_key)
);

CREATE TABLE task_executions (
    id                    UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    workflow_execution_id UUID         NOT NULL REFERENCES workflow_executions (id),
    task_key              VARCHAR(100) NOT NULL,
    handler_type          VARCHAR(100) NOT NULL,
    depends_on            JSONB        NOT NULL,
    status                VARCHAR(20)  NOT NULL,
    attempt_count         INTEGER      NOT NULL DEFAULT 0,
    active_fencing_token  BIGINT,
    output_json           JSONB,
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at            TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_task_executions_key UNIQUE (workflow_execution_id, task_key)
);

CREATE INDEX idx_task_executions_ready ON task_executions (updated_at) WHERE status = 'READY';

CREATE SEQUENCE task_fencing_token_seq;

CREATE TABLE task_attempts (
    id                UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    task_execution_id UUID        NOT NULL REFERENCES task_executions (id),
    attempt_number    INTEGER     NOT NULL,
    fencing_token     BIGINT      NOT NULL UNIQUE,
    status            VARCHAR(20) NOT NULL,
    started_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at       TIMESTAMPTZ,
    error_message     TEXT,
    CONSTRAINT uq_task_attempts_number UNIQUE (task_execution_id, attempt_number)
);
