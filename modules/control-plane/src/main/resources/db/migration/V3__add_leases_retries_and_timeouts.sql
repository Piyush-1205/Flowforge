ALTER TABLE workflow_executions
    ADD COLUMN version         BIGINT      NOT NULL DEFAULT 0,
    ADD COLUMN timeout_seconds INTEGER,
    ADD COLUMN timeout_at      TIMESTAMPTZ;

-- Existing rows keep Phase 2 semantics (one attempt); new rows always set these explicitly.
ALTER TABLE task_executions
    ADD COLUMN max_attempts     INTEGER     NOT NULL DEFAULT 1,
    ADD COLUMN timeout_seconds  INTEGER     NOT NULL DEFAULT 300,
    ADD COLUMN lease_expires_at TIMESTAMPTZ,
    ADD COLUMN deadline_at      TIMESTAMPTZ,
    ADD COLUMN next_attempt_at  TIMESTAMPTZ;

ALTER TABLE task_attempts
    ADD COLUMN worker_id VARCHAR(100),
    ADD COLUMN retryable BOOLEAN;

-- Tasks stranded by a Phase 2 process crash become immediately recoverable by the sweeper.
UPDATE task_executions SET lease_expires_at = now() WHERE status IN ('DISPATCHED', 'RUNNING');

CREATE INDEX idx_task_executions_lease ON task_executions (lease_expires_at)
    WHERE status IN ('DISPATCHED', 'RUNNING', 'CANCEL_REQUESTED');
CREATE INDEX idx_task_executions_deadline ON task_executions (deadline_at)
    WHERE status IN ('RUNNING', 'CANCEL_REQUESTED');
CREATE INDEX idx_task_executions_retry ON task_executions (next_attempt_at) WHERE status = 'RETRY_WAIT';
CREATE INDEX idx_task_executions_failed ON task_executions (updated_at) WHERE status IN ('FAILED', 'TIMED_OUT');
CREATE INDEX idx_workflow_executions_timeout ON workflow_executions (timeout_at) WHERE status = 'RUNNING';
